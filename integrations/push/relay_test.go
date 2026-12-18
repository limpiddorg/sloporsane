package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

var (
	delivery   = strings.Repeat("a", 64)
	management = strings.Repeat("b", 64)
	reference  = strings.Repeat("c", 64)
	nonce      = strings.Repeat("d", 64)
	register   = fmt.Sprintf(`{"token":"phone","delivery":%q,"management":%q,"nonce":%q}`, delivery, management, nonce)
	create     = strings.TrimSuffix(register, "}") + `,"create":true}`
	notify     = fmt.Sprintf(`{"reference":%q}`, reference)
)

func confirm(body, code string) string {
	return strings.TrimSuffix(body, "}") + fmt.Sprintf(`,"proof":%q}`, code)
}

func check(t *testing.T, h http.Handler, method, path, key, body string, status int) {
	t.Helper()
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.Header.Set("Authorization", "Bearer "+key)
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if w.Code != status || w.Body.Len() != 0 {
		t.Fatalf("%s %s: got %d, want %d with empty body", method, path, w.Code, status)
	}
}

func TestProfile(t *testing.T) {
	file := filepath.Join(t.TempDir(), "db")
	var sent []string
	var code string
	open := func() relay {
		db, err := openStore(file)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { db.Close() })
		return relay{db, func(_ context.Context, token string, data map[string]string) sendResult {
			if data["nonce"] == nonce && hexID.MatchString(data["challenge"]) && len(data) == 2 {
				code = data["challenge"]
				return accepted
			}
			sent = append(sent, token+data["reference"])
			return accepted
		}}
	}
	s := open()
	h := s.routes()
	const path = "/v1/registrations"
	check(t, h, "POST", path, management, register, 401)
	check(t, h, "POST", path, management, strings.Replace(create, management, delivery, 1), 400)
	check(t, h, "POST", path, delivery, create, 401)
	check(t, h, "POST", path, management, create, 202)
	check(t, h, "POST", "/v1/notify", delivery, notify, 401)
	check(t, h, "POST", path, management, confirm(create, reference), 401)
	for _, field := range []string{"phone", delivery, nonce} {
		check(t, h, "POST", path, management, confirm(strings.Replace(create, field, reference, 1), code), 401)
	}
	check(t, h, "POST", path, management, confirm(create, code), 204)
	check(t, h, "POST", path, management, confirm(create, code), 401)
	check(t, h, "POST", path, management, register, 204)
	check(t, h, "POST", path, delivery, register, 401)
	check(t, h, "POST", path, reference, strings.Replace(register, management, reference, 1), 401)
	check(t, h, "POST", path, management, strings.Replace(register, delivery, reference, 1), 401)
	old := code
	fresh := strings.Replace(register, "phone", "fresh", 1)
	check(t, h, "POST", path, management, fresh, 202)
	check(t, h, "POST", path, management, confirm(fresh, old), 401)
	check(t, h, "POST", path, management, confirm(fresh, code), 204)
	check(t, h, "DELETE", path, delivery, "", 401)
	check(t, h, "POST", "/v1/notify", management, notify, 401)
	for _, invalid := range []string{notify + notify, strings.Replace(notify, reference, strings.ToUpper(reference), 1),
		strings.Replace(notify, "}", `,"text":"private"}`, 1), `{}`, notify + strings.Repeat(" ", 8200)} {
		check(t, h, "POST", "/v1/notify", delivery, invalid, 400)
	}
	check(t, h, "POST", "/v1/notify", delivery, notify, 204)
	s.db.Close()
	s = open()
	h = s.routes()
	check(t, h, "POST", "/v1/notify", delivery, notify, 204)
	if !reflect.DeepEqual(sent, []string{"fresh" + reference}) {
		t.Fatal("expected one delivery to refreshed token across restart")
	}
	check(t, h, "POST", path, management, register, 202)
	check(t, h, "DELETE", path, management, "", 204)
	check(t, h, "POST", path, management, confirm(register, code), 401)
	check(t, h, "POST", path, management, confirm(create, code), 401)
	check(t, h, "POST", "/v1/notify", delivery, notify, 401)
	check(t, h, "POST", path, management, register, 401)
	var count int
	if err := s.db.QueryRow("SELECT count(*) FROM attempts").Scan(&count); err != nil || count != 0 {
		t.Fatal("deletion did not clear attempts", err)
	}
}

func TestChallengeExpiryAndBudget(t *testing.T) {
	db, err := openStore(filepath.Join(t.TempDir(), "db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var code string
	h := relay{db, func(_ context.Context, _ string, data map[string]string) sendResult {
		code = data["challenge"]
		return accepted
	}}.routes()
	const path = "/v1/registrations"
	for range 5 {
		check(t, h, "POST", path, management, create, 202)
	}
	check(t, h, "POST", path, management, create, 429)
	if _, err := db.Exec("UPDATE challenges SET created = 0"); err != nil {
		t.Fatal(err)
	}
	check(t, h, "POST", path, management, confirm(create, code), 401)
	check(t, h, "POST", path, management, create, 202)
}

func TestRateAndRetry(t *testing.T) {
	db, err := openStore(filepath.Join(t.TempDir(), "db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	calls := 0
	h := relay{db, func(context.Context, string, map[string]string) sendResult {
		calls++
		if calls == 1 {
			return failed
		}
		return accepted
	}}.routes()
	if _, err := db.Exec(`INSERT INTO registrations VALUES (?, ?, 'phone', unixepoch())`, digest(delivery), digest(management)); err != nil {
		t.Fatal(err)
	}
	check(t, h, "POST", "/v1/notify", delivery, notify, 502)
	check(t, h, "POST", "/v1/notify", delivery, notify, 204)
	for i := 2; i < perMinute; i++ {
		check(t, h, "POST", "/v1/notify", delivery, fmt.Sprintf(`{"reference":"%064x"}`, i), 204)
	}
	check(t, h, "POST", "/v1/notify", delivery, notify, 204)
	check(t, h, "POST", "/v1/notify", delivery, strings.Replace(notify, reference, strings.Repeat("0", 64), 1), 429)
	if calls != perMinute {
		t.Fatal("unexpected number of FCM requests", calls)
	}
	if _, err := db.Exec("UPDATE attempts SET created = 0"); err != nil {
		t.Fatal(err)
	}
	check(t, h, "POST", "/v1/notify", delivery, notify, 204)
	if calls != perMinute+1 {
		t.Fatal("deduplication did not expire")
	}
}

func TestFCMDataOnly(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var got any
		want := map[string]any{"message": map[string]any{
			"token": "phone", "android": map[string]any{"priority": "HIGH"},
			"data": map[string]any{"reference": reference},
		}}
		if r.Method != "POST" || json.NewDecoder(r.Body).Decode(&got) != nil || !reflect.DeepEqual(got, want) {
			t.Error("unexpected FCM request")
		}
	}))
	defer upstream.Close()
	if fcmSender(upstream.Client(), upstream.URL)(t.Context(), "phone", map[string]string{"reference": reference}) != accepted {
		t.Fatal("expected FCM success")
	}
}

func TestMigrationAndCleanup(t *testing.T) {
	file := filepath.Join(t.TempDir(), "db")
	db, err := sql.Open("sqlite3", file)
	if err != nil {
		t.Fatal(err)
	}
	exec := func(query string, args ...any) {
		t.Helper()
		if _, err := db.Exec(query, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec(`CREATE TABLE registrations (delivery BLOB PRIMARY KEY, management BLOB UNIQUE NOT NULL, token TEXT NOT NULL)`)
	exec(`INSERT INTO registrations VALUES (?, ?, 'phone')`, digest(delivery), digest(management))
	reopen := func() http.Handler {
		db.Close()
		db, err = openStore(file)
		if err != nil {
			t.Fatal(err)
		}
		return relay{db, func(context.Context, string, map[string]string) sendResult { return accepted }}.routes()
	}
	h := reopen()
	defer func() { db.Close() }()
	assertCounts := func(registrations, attempts, challenges int) {
		t.Helper()
		for table, want := range map[string]int{"registrations": registrations, "attempts": attempts, "challenges": challenges} {
			var got int
			if err := db.QueryRow("SELECT count(*) FROM " + table).Scan(&got); err != nil || got != want {
				t.Fatalf("%s: got %d, want %d: %v", table, got, want, err)
			}
		}
	}
	assertCounts(1, 0, 0)
	const path = "/v1/registrations"
	exec(`UPDATE registrations SET last_seen = unixepoch() - 90 * 86400`)
	check(t, h, "POST", path, management, register, 204)
	check(t, h, "POST", "/v1/notify", delivery, notify, 204)
	change := strings.Replace(register, "phone", "fresh", 1)
	check(t, h, "POST", path, management, change, 202)
	if err := cleanup(db); err != nil {
		t.Fatal(err)
	}
	assertCounts(1, 1, 1)
	exec(`UPDATE attempts SET created = unixepoch() - 86400`)
	exec(`UPDATE challenges SET created = unixepoch() - 60`)
	if err := cleanup(db); err != nil {
		t.Fatal(err)
	}
	assertCounts(1, 0, 0)
	exec(`UPDATE registrations SET last_seen = unixepoch() - 90 * 86400`)
	check(t, h, "POST", "/v1/notify", delivery, notify, 204)
	check(t, h, "POST", path, management, change, 202)
	h = reopen()
	assertCounts(0, 0, 1)
	check(t, h, "POST", path, management, register, 401)
}

func TestFCMTokenRemoval(t *testing.T) {
	const body = `{"error":{"details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"UNREGISTERED"}]}}`
	for _, tc := range []struct {
		status int
		body   string
		want   int
	}{
		{404, body, 1},
		{503, body, 3},
		{404, `{"error":{"message":"UNREGISTERED"}}`, 3},
		{404, strings.Replace(body, "FcmError", "Other", 1), 3},
		{404, strings.Replace(body, "UNREGISTERED", "INVALID_ARGUMENT", 1), 3},
		{404, body + "!", 3},
	} {
		upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(tc.status)
			fmt.Fprint(w, tc.body)
		}))
		defer upstream.Close()
		db, err := openStore(filepath.Join(t.TempDir(), "db"))
		if err != nil {
			t.Fatal(err)
		}
		defer db.Close()
		if _, err := db.Exec(`INSERT INTO registrations VALUES (?, ?, 'phone', unixepoch()),
			('d2','m2','phone',unixepoch()), ('d3','m3','other',unixepoch())`, digest(delivery), digest(management)); err != nil {
			t.Fatal(err)
		}
		h := relay{db, fcmSender(upstream.Client(), upstream.URL)}.routes()
		check(t, h, "POST", "/v1/notify", delivery, notify, 502)
		var count int
		var other bool
		if err := db.QueryRow(`SELECT count(*), max(token = 'other') FROM registrations`).Scan(&count, &other); err != nil || count != tc.want || !other {
			t.Fatalf("FCM %d %s: got %d registrations, want %d including other: %v", tc.status, tc.body, count, tc.want, err)
		}
	}
}
