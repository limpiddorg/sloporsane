package main

import (
	"crypto/sha256"
	"crypto/subtle"
	"database/sql"
	"encoding/json"
	"io"
	"net/http"
	"regexp"
	"strings"

	_ "github.com/ncruces/go-sqlite3/driver"
)

const perMinute = 30

var hexID = regexp.MustCompile(`^[0-9a-f]{64}$`)

type relay struct {
	db         *sql.DB
	enrollment string
	send       sender
}

func openStore(path string) (*sql.DB, error) {
	db, err := sql.Open("sqlite3", "file:"+path+"?_pragma=foreign_keys(on)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	_, err = db.Exec(`
		CREATE TABLE IF NOT EXISTS registrations (
			delivery BLOB PRIMARY KEY, management BLOB UNIQUE NOT NULL, token TEXT NOT NULL
		);
		CREATE TABLE IF NOT EXISTS attempts (
			delivery BLOB NOT NULL REFERENCES registrations(delivery) ON DELETE CASCADE,
			reference BLOB, created INTEGER NOT NULL DEFAULT (unixepoch()),
			UNIQUE(delivery, reference)
		);
		CREATE INDEX IF NOT EXISTS recent ON attempts(delivery, created);
		CREATE INDEX IF NOT EXISTS expiry ON attempts(created);`)
	if err != nil {
		db.Close()
		return nil, err
	}
	return db, nil
}

func (s relay) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1/registrations", s.register)
	mux.HandleFunc("DELETE /v1/registrations", s.remove)
	mux.HandleFunc("POST /v1/notify", s.notify)
	return mux
}

func digest(value string) []byte {
	h := sha256.Sum256([]byte(value))
	return h[:]
}

func bearer(r *http.Request) string {
	value, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	if !ok {
		return ""
	}
	return value
}

func decode(w http.ResponseWriter, r *http.Request, dst any) bool {
	d := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192))
	d.DisallowUnknownFields()
	return d.Decode(dst) == nil && d.Decode(new(json.RawMessage)) == io.EOF
}

func writeResult(w http.ResponseWriter, result sql.Result, err error) {
	var n int64
	if err == nil {
		n, err = result.RowsAffected()
	}
	switch {
	case err != nil:
		w.WriteHeader(http.StatusInternalServerError)
	case n == 0:
		w.WriteHeader(http.StatusUnauthorized)
	default:
		w.WriteHeader(http.StatusNoContent)
	}
}

func (s relay) register(w http.ResponseWriter, r *http.Request) {
	var body struct{ Token, Delivery, Management string }
	if !decode(w, r, &body) || body.Token == "" || len(body.Token) > 4096 ||
		strings.ContainsAny(body.Token, " \r\n\t") || !hexID.MatchString(body.Delivery) ||
		!hexID.MatchString(body.Management) || body.Delivery == body.Management {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	key := bearer(r)
	delivery, management := digest(body.Delivery), digest(body.Management)
	var result sql.Result
	var err error
	switch {
	case subtle.ConstantTimeCompare([]byte(key), []byte(s.enrollment)) == 1:
		result, err = s.db.Exec(`INSERT OR IGNORE INTO registrations VALUES (?, ?, ?)
			ON CONFLICT(delivery) DO UPDATE SET token = excluded.token
			WHERE management = excluded.management`, delivery, management, body.Token)
	case subtle.ConstantTimeCompare([]byte(key), []byte(body.Management)) == 1:
		result, err = s.db.Exec(`UPDATE registrations SET token = ? WHERE delivery = ? AND management = ?`,
			body.Token, delivery, management)
	default:
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	writeResult(w, result, err)
}

func (s relay) remove(w http.ResponseWriter, r *http.Request) {
	result, err := s.db.Exec(`DELETE FROM registrations WHERE management = ?`, digest(bearer(r)))
	writeResult(w, result, err)
}

func (s relay) notify(w http.ResponseWriter, r *http.Request) {
	var body struct{ Reference string }
	if !decode(w, r, &body) || !hexID.MatchString(body.Reference) {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	delivery, reference := digest(bearer(r)), digest(body.Reference)
	token, status := s.reserve(delivery, reference)
	if status != 0 {
		w.WriteHeader(status)
		return
	}
	if !s.send(r.Context(), token, body.Reference) {
		// Allow retries, but count failed FCM calls against the same budget.
		_, err := s.db.Exec(`UPDATE attempts SET reference = NULL WHERE delivery = ? AND reference = ?`, delivery, reference)
		if err != nil {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		w.WriteHeader(http.StatusBadGateway)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// Reserve before contacting FCM so concurrent duplicates cannot both send.
func (s relay) reserve(delivery, reference []byte) (string, int) {
	tx, err := s.db.Begin()
	if err != nil {
		return "", http.StatusInternalServerError
	}
	defer tx.Rollback()
	var token string
	err = tx.QueryRow(`SELECT token FROM registrations WHERE delivery = ?`, delivery).Scan(&token)
	if err == sql.ErrNoRows {
		return "", http.StatusUnauthorized
	}
	if err != nil {
		return "", http.StatusInternalServerError
	}
	if _, err := tx.Exec(`DELETE FROM attempts WHERE created <= unixepoch() - 86400`); err != nil {
		return "", http.StatusInternalServerError
	}
	result, err := tx.Exec(`INSERT OR IGNORE INTO attempts(delivery, reference) VALUES (?, ?)`, delivery, reference)
	if err != nil {
		return "", http.StatusInternalServerError
	}
	n, err := result.RowsAffected()
	if err != nil {
		return "", http.StatusInternalServerError
	}
	if n == 0 {
		return "", http.StatusNoContent
	}
	var count int
	err = tx.QueryRow(`SELECT count(*) FROM attempts WHERE delivery = ? AND created > unixepoch() - 60`, delivery).Scan(&count)
	if err != nil {
		return "", http.StatusInternalServerError
	}
	if count > perMinute {
		return "", http.StatusTooManyRequests
	}
	if err := tx.Commit(); err != nil {
		return "", http.StatusInternalServerError
	}
	return token, 0
}
