package main

import (
	"context"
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
		return relay{db, func(_ context.Context, token string, data map[string]string) bool {
			if data["nonce"] == nonce && hexID.MatchString(data["challenge"]) && len(data) == 2 {
				code = data["challenge"]
				return true
			}
			sent = append(sent, token+data["reference"])
			return true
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
	h := relay{db, func(_ context.Context, _ string, data map[string]string) bool {
		code = data["challenge"]
		return true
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
	h := relay{db, func(context.Context, string, map[string]string) bool {
		calls++
		return calls != 1
	}}.routes()
	if _, err := db.Exec(`INSERT INTO registrations VALUES (?, ?, 'phone')`, digest(delivery), digest(management)); err != nil {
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
	if !fcmSender(upstream.Client(), upstream.URL)(t.Context(), "phone", map[string]string{"reference": reference}) {
		t.Fatal("expected FCM success")
	}
}
