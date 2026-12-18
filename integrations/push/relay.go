package main

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"regexp"
	"strings"

	_ "github.com/ncruces/go-sqlite3/driver"
)

const perMinute = 30

const (
	expireChallenges = `DELETE FROM challenges WHERE created <= unixepoch() - 60`
	expireAttempts   = `DELETE FROM attempts WHERE created <= unixepoch() - 86400`
)

var hexID = regexp.MustCompile(`^[0-9a-f]{64}$`)

type relay struct {
	db   *sql.DB
	send sender
}

func openStore(path string) (*sql.DB, error) {
	db, err := sql.Open("sqlite3", "file:"+path+"?_pragma=foreign_keys(on)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	if err = initializeStore(db); err == nil {
		err = cleanup(db)
	}
	if err != nil {
		db.Close()
		return nil, err
	}
	return db, nil
}

func initializeStore(db *sql.DB) error {
	tx, err := db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	_, err = tx.Exec(`
		CREATE TABLE IF NOT EXISTS registrations (
			delivery BLOB PRIMARY KEY, management BLOB UNIQUE NOT NULL, token TEXT NOT NULL,
			last_seen INTEGER NOT NULL
		);
		CREATE TABLE IF NOT EXISTS challenges (
			proof BLOB, target BLOB NOT NULL, delivery BLOB NOT NULL, management BLOB NOT NULL,
			nonce TEXT NOT NULL, initial INTEGER NOT NULL, created INTEGER NOT NULL DEFAULT (unixepoch())
		);
		CREATE TRIGGER IF NOT EXISTS revoke_challenges AFTER DELETE ON registrations BEGIN
			UPDATE challenges SET proof = NULL WHERE management = OLD.management;
		END;
		CREATE TABLE IF NOT EXISTS attempts (
			delivery BLOB NOT NULL REFERENCES registrations(delivery) ON DELETE CASCADE,
			reference BLOB, created INTEGER NOT NULL DEFAULT (unixepoch()),
			UNIQUE(delivery, reference)
		);
		CREATE INDEX IF NOT EXISTS recent ON attempts(delivery, created);
		CREATE INDEX IF NOT EXISTS expiry ON attempts(created);`)
	if err != nil {
		return err
	}
	var tracked bool
	if err := tx.QueryRow(`SELECT EXISTS(SELECT 1 FROM pragma_table_info('registrations') WHERE name = 'last_seen')`).Scan(&tracked); err != nil {
		return err
	}
	if !tracked {
		// Older databases have no phone activity history. Start their grace period once.
		if _, err := tx.Exec(`ALTER TABLE registrations ADD COLUMN last_seen INTEGER NOT NULL DEFAULT 0;
			UPDATE registrations SET last_seen = unixepoch()`); err != nil {
			return err
		}
	}
	return tx.Commit()
}

func cleanup(db *sql.DB) error {
	for _, query := range []string{expireChallenges, expireAttempts,
		`DELETE FROM registrations WHERE last_seen <= unixepoch() - 90 * 86400`} {
		if _, err := db.Exec(query); err != nil {
			return err
		}
	}
	return nil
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

type registration struct {
	Token, Delivery, Management, Nonce, Proof string
	Create                                    bool
}

func (s relay) register(w http.ResponseWriter, r *http.Request) {
	var body registration
	if !decode(w, r, &body) || body.Token == "" || len(body.Token) > 4096 ||
		strings.ContainsAny(body.Token, "/ \r\n\t") || !hexID.MatchString(body.Delivery) ||
		!hexID.MatchString(body.Management) || body.Delivery == body.Management {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	if subtle.ConstantTimeCompare([]byte(bearer(r)), []byte(body.Management)) != 1 {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	challenge, status := s.verify(body)
	if challenge != "" && !s.deliver(r, body.Token, map[string]string{"nonce": body.Nonce, "challenge": challenge}) {
		status = http.StatusBadGateway
	}
	w.WriteHeader(status)
}

// Reserve before contacting FCM. Only a client that receives the silent message
// can finish this exact registration. Refresh cannot recreate a deleted profile.
func (s relay) verify(body registration) (string, int) {
	tx, err := s.db.Begin()
	if err != nil {
		return "", http.StatusInternalServerError
	}
	defer tx.Rollback()
	delivery, management, target := digest(body.Delivery), digest(body.Management), digest(body.Token)
	var current string
	err = tx.QueryRow(`SELECT token FROM registrations WHERE delivery = ? AND management = ?`, delivery, management).Scan(&current)
	if err != nil && err != sql.ErrNoRows {
		return "", http.StatusInternalServerError
	}
	if body.Create != (err == sql.ErrNoRows) {
		return "", http.StatusUnauthorized
	}
	if current == body.Token && body.Proof == "" {
		if _, err := tx.Exec(`UPDATE registrations SET last_seen = unixepoch() WHERE delivery = ?`, delivery); err != nil || tx.Commit() != nil {
			return "", http.StatusInternalServerError
		}
		return "", http.StatusNoContent
	}
	if !hexID.MatchString(body.Nonce) || (body.Proof != "" && !hexID.MatchString(body.Proof)) {
		return "", http.StatusBadRequest
	}
	if _, err := tx.Exec(expireChallenges); err != nil {
		return "", http.StatusInternalServerError
	}
	if body.Proof == "" {
		var total, attempts int
		if err := tx.QueryRow(`SELECT count(*), count(*) FILTER (WHERE target = ?) FROM challenges`, target).Scan(&total, &attempts); err != nil {
			return "", http.StatusInternalServerError
		}
		if attempts >= 5 || total >= 120 {
			return "", http.StatusTooManyRequests
		}
		var random [32]byte
		rand.Read(random[:])
		code := hex.EncodeToString(random[:])
		_, err := tx.Exec(`INSERT INTO challenges (proof, target, delivery, management, nonce, initial) VALUES (?, ?, ?, ?, ?, ?)`,
			digest(code), target, delivery, management, body.Nonce, body.Create)
		if err != nil || tx.Commit() != nil {
			return "", http.StatusInternalServerError
		}
		return code, http.StatusAccepted
	}
	var valid bool
	err = tx.QueryRow(`SELECT EXISTS(SELECT 1 FROM challenges WHERE proof = ? AND target = ? AND delivery = ?
		AND management = ? AND nonce = ? AND initial = ?)`, digest(body.Proof), target, delivery, management, body.Nonce, body.Create).Scan(&valid)
	if err != nil {
		return "", http.StatusInternalServerError
	}
	if !valid {
		return "", http.StatusUnauthorized
	}
	// Invalidate outstanding challenges for this pair but retain the rate budget.
	if _, err := tx.Exec(`UPDATE challenges SET proof = NULL WHERE delivery = ? AND management = ?`, delivery, management); err != nil {
		return "", http.StatusInternalServerError
	}
	result, err := tx.Exec(`INSERT OR IGNORE INTO registrations (delivery, management, token, last_seen) VALUES (?, ?, ?, unixepoch())
		ON CONFLICT(delivery) DO UPDATE SET token = excluded.token, last_seen = excluded.last_seen
		WHERE management = excluded.management`, delivery, management, body.Token)
	if err != nil {
		return "", http.StatusInternalServerError
	}
	if n, _ := result.RowsAffected(); n != 1 {
		return "", http.StatusUnauthorized
	}
	if tx.Commit() != nil {
		return "", http.StatusInternalServerError
	}
	return "", http.StatusNoContent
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
	if !s.deliver(r, token, map[string]string{"reference": body.Reference}) {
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
	if _, err := tx.Exec(expireAttempts); err != nil {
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
