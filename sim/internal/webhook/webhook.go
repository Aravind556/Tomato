// Package webhook plays the payment provider: it builds and signs payment events.
package webhook

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"time"
)

type event struct {
	ID   string `json:"id"`
	Type string `json:"type"`
	Data data   `json:"data"`
}

type data struct {
	OrderID string      `json:"order_id"`
	Amount  json.Number `json:"amount"`
}

// Succeeded is the body of a payment.succeeded event. The amount is a json.Number: the exact digits the
// API sent as the order's total, never rounded through a float.
func Succeeded(eventID, orderID string, amount json.Number) ([]byte, error) {
	return json.Marshal(event{ID: eventID, Type: "payment.succeeded", Data: data{orderID, amount}})
}

// Sign returns the X-Signature header: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<body>")>.
func Sign(secret string, at time.Time, body []byte) string {
	mac := hmac.New(sha256.New, []byte(secret))
	fmt.Fprintf(mac, "%d.", at.Unix())
	mac.Write(body)
	return fmt.Sprintf("t=%d,v1=%s", at.Unix(), hex.EncodeToString(mac.Sum(nil)))
}
