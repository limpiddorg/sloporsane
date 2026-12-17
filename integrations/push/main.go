package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"

	"golang.org/x/oauth2"
	"golang.org/x/oauth2/google"
)

func main() {
	secret, err := os.ReadFile("/run/secrets/enrollment")
	enrollment := strings.TrimSpace(string(secret))
	if err != nil || len(enrollment) < 32 || strings.ContainsAny(enrollment, " \r\n\t") {
		log.Fatal("Missing or invalid enrollment secret")
	}
	key, err := os.ReadFile("/run/secrets/firebase.json")
	if err != nil {
		log.Fatal("Cannot read Firebase service account")
	}
	// Bound the token exchange as well as requests to the messaging API.
	ctx := context.WithValue(context.Background(), oauth2.HTTPClient, &http.Client{Timeout: 5 * time.Second})
	creds, err := google.CredentialsFromJSONWithType(ctx, key, google.ServiceAccount,
		"https://www.googleapis.com/auth/firebase.messaging")
	if err != nil || creds.ProjectID == "" {
		log.Fatal("Invalid Firebase service account")
	}
	client := oauth2.NewClient(ctx, creds.TokenSource)
	client.Timeout = 10 * time.Second
	endpoint := "https://fcm.googleapis.com/v1/projects/" + url.PathEscape(creds.ProjectID) + "/messages:send"
	db, err := openStore("/data/push.sqlite")
	if err != nil {
		log.Fatal("Cannot initialize push database: ", err)
	}
	server := http.Server{
		Addr:         ":8080",
		Handler:      relay{db, enrollment, fcmSender(client, endpoint)}.routes(),
		ReadTimeout:  5 * time.Second,
		WriteTimeout: 20 * time.Second,
		IdleTimeout:  60 * time.Second,
	}
	log.Fatal(server.ListenAndServe())
}

type sender func(ctx context.Context, token, reference string) bool

func fcmSender(client *http.Client, endpoint string) sender {
	return func(ctx context.Context, token, reference string) bool {
		payload, err := json.Marshal(map[string]any{"message": map[string]any{
			"token":   token,
			"android": map[string]string{"priority": "HIGH"},
			"data":    map[string]string{"reference": reference},
		}})
		if err != nil {
			return false
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(payload))
		if err != nil {
			return false
		}
		req.Header.Set("Content-Type", "application/json")
		resp, err := client.Do(req)
		if err != nil {
			return false
		}
		defer resp.Body.Close()
		io.Copy(io.Discard, io.LimitReader(resp.Body, 8192))
		return resp.StatusCode == http.StatusOK
	}
}
