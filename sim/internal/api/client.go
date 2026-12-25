// Package api is a small client for the Tomato Live HTTP API. Every call is timed and counted in the report.
package api

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"

	"tomato/sim/internal/geo"
	"tomato/sim/internal/report"
	"tomato/sim/internal/webhook"
)

// Client is safe for use by many goroutines.
type Client struct {
	base    string
	secret  string // payment webhook secret
	calls   *http.Client
	streams *http.Client
	report  *report.Report
}

func New(base, webhookSecret string, r *report.Report) *Client {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	// The default keeps only 2 idle connections per host: with 100 riders nearly every call would reconnect.
	transport.MaxIdleConns = 1000
	transport.MaxIdleConnsPerHost = 1000
	return &Client{
		base:    strings.TrimRight(base, "/"),
		secret:  webhookSecret,
		calls:   &http.Client{Transport: transport, Timeout: 30 * time.Second},
		streams: &http.Client{Transport: transport}, // a tracking stream stays open: no timeout
		report:  r,
	}
}

// Error is an answer with an error status. Code is error.code of the API's envelope.
type Error struct {
	Status  int
	Code    string `json:"code"`
	Message string `json:"message"`
}

func (e *Error) Error() string { return fmt.Sprintf("HTTP %d %s: %s", e.Status, e.Code, e.Message) }

// Code is the API's error code in err, or "" when err is not an answer from the API.
func Code(err error) string {
	var apiErr *Error
	if errors.As(err, &apiErr) {
		return apiErr.Code
	}
	return ""
}

// Retryable: the network failed, or the server asked us to come back later (429, 5xx).
func Retryable(err error) bool {
	var apiErr *Error
	if errors.As(err, &apiErr) {
		return apiErr.Status == http.StatusTooManyRequests || apiErr.Status >= 500
	}
	return err != nil
}

type request struct {
	name    string // row in the report
	method  string
	path    string
	token   string
	headers map[string]string
	body    any // sent as JSON; []byte is sent as it is
}

// do sends the request and decodes a 2xx answer into out (when not nil). Other statuses return an *Error.
func (c *Client) do(ctx context.Context, r request, out any) error {
	raw, ok := r.body.([]byte)
	if !ok && r.body != nil {
		var err error
		if raw, err = json.Marshal(r.body); err != nil {
			return err
		}
	}
	req, err := http.NewRequestWithContext(ctx, r.method, c.base+r.path, bytes.NewReader(raw))
	if err != nil {
		return err
	}
	if raw != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if r.token != "" {
		req.Header.Set("Authorization", "Bearer "+r.token)
	}
	for name, value := range r.headers {
		req.Header.Set(name, value)
	}

	start := time.Now()
	res, err := c.calls.Do(req)
	if err != nil {
		return c.networkError(ctx, r.name, err)
	}
	defer res.Body.Close()
	answer, err := io.ReadAll(res.Body)
	if err != nil {
		return c.networkError(ctx, r.name, err)
	}
	c.report.Latency(r.name, time.Since(start))

	if res.StatusCode >= 300 {
		var envelope struct{ Error Error }
		_ = json.Unmarshal(answer, &envelope) // not JSON: the status alone must do
		envelope.Error.Status = res.StatusCode
		if res.StatusCode >= 500 {
			c.report.Problem("%s: %v", r.name, &envelope.Error)
		}
		return &envelope.Error
	}
	if out == nil {
		return nil
	}
	if err := json.Unmarshal(answer, out); err != nil {
		return fmt.Errorf("%s: unexpected answer: %w", r.name, err)
	}
	return nil
}

func (c *Client) networkError(ctx context.Context, name string, err error) error {
	if ctx.Err() == nil { // when the run is being stopped, a cut connection is not worth counting
		c.report.Count("network errors")
	}
	return fmt.Errorf("%s: %w", name, err)
}

// ---------------------------------------------------------------- setup and admin

type Actor struct {
	ID       string
	Token    string
	Capacity int // riders only
}

type Actors struct {
	Riders      []Actor
	Restaurants []Actor
	Customers   []Actor
}

func (c *Client) CreateActors(ctx context.Context, riders, restaurants, customers int, near geo.Point,
	capacity int) (Actors, error) {
	var out Actors
	err := c.do(ctx, request{name: "create actors", method: "POST", path: "/api/eval/actors", body: map[string]any{
		"riders": riders, "restaurants": restaurants, "customers": customers, "near": near,
		"rider_capacity": capacity}}, &out)
	return out, err
}

func (c *Client) Login(ctx context.Context, email, password string) (token string, err error) {
	var out struct{ Token string }
	err = c.do(ctx, request{name: "admin login", method: "POST", path: "/api/auth/login",
		body: map[string]string{"email": email, "password": password}}, &out)
	return out.Token, err
}

type Invariants struct {
	DoubleAssigned   int
	RidersOverloaded int
}

func (c *Client) Invariants(ctx context.Context, admin string) (Invariants, error) {
	// Pointers tell a missing field from a 0: without the numbers the check must not pass.
	var out struct {
		DoubleAssigned   *int `json:"double_assigned_orders"`
		RidersOverloaded *int `json:"riders_over_capacity"`
	}
	err := c.do(ctx, request{name: "admin invariants", method: "GET", path: "/api/admin/invariants", token: admin}, &out)
	if err != nil {
		return Invariants{}, err
	}
	if out.DoubleAssigned == nil || out.RidersOverloaded == nil {
		return Invariants{}, errors.New("admin invariants: a field is missing in the answer")
	}
	return Invariants{DoubleAssigned: *out.DoubleAssigned, RidersOverloaded: *out.RidersOverloaded}, nil
}

// ---------------------------------------------------------------- orders

type Order struct {
	ID       string
	Status   string
	Total    json.Number
	Surge    float64 `json:"surge_multiplier"`
	Batched  bool
	Timeline []Event
}

type Event struct {
	Type     string
	At       time.Time
	ToStatus string `json:"to_status"`
}

func (c *Client) PlaceOrder(ctx context.Context, token, idempotencyKey, restaurantID string) (Order, error) {
	var out Order
	err := c.do(ctx, request{name: "place order", method: "POST", path: "/api/orders", token: token,
		headers: map[string]string{"Idempotency-Key": idempotencyKey},
		body:    map[string]any{"restaurant_id": restaurantID}}, &out)
	return out, err
}

func (c *Client) GetOrder(ctx context.Context, token, id string) (Order, error) {
	var out Order
	err := c.do(ctx, request{name: "get order", method: "GET", path: "/api/orders/" + id, token: token}, &out)
	return out, err
}

func (c *Client) SetStatus(ctx context.Context, token, id, status string) error {
	return c.do(ctx, request{name: "change status", method: "POST", path: "/api/orders/" + id + "/status",
		token: token, body: map[string]string{"status": status}}, nil)
}

// Pay sends a signed payment.succeeded webhook. duplicate is what the API answered: it had seen eventID before.
func (c *Client) Pay(ctx context.Context, eventID string, order Order) (duplicate bool, err error) {
	body, err := webhook.Succeeded(eventID, order.ID, order.Total)
	if err != nil {
		return false, err
	}
	var out struct{ Duplicate bool }
	err = c.do(ctx, request{name: "payment webhook", method: "POST", path: "/api/payments/webhook",
		headers: map[string]string{"X-Signature": webhook.Sign(c.secret, time.Now(), body)}, body: body}, &out)
	return out.Duplicate, err
}

// ---------------------------------------------------------------- riders

type Offer struct {
	ID      string `json:"offer_id"`
	OrderID string `json:"order_id"`
	Pickup  geo.Point
	Dropoff geo.Point
	Batched bool
}

// Ping reports the rider's position. at travels through the tracking stream, so the watcher can tell how long
// the update took to arrive.
func (c *Client) Ping(ctx context.Context, rider Actor, pos geo.Point, at time.Time) error {
	return c.do(ctx, request{name: "location ping", method: "POST", path: "/api/riders/" + rider.ID + "/location",
		token: rider.Token, body: map[string]any{"lat": pos.Lat, "lng": pos.Lng, "ts": at.UnixMilli()}}, nil)
}

func (c *Client) Offers(ctx context.Context, rider Actor) ([]Offer, error) {
	var out struct{ Offers []Offer }
	err := c.do(ctx, request{name: "list offers", method: "GET", path: "/api/riders/" + rider.ID + "/offers",
		token: rider.Token}, &out)
	return out.Offers, err
}

// Answer accepts or declines an offer; action is "accept" or "decline".
func (c *Client) Answer(ctx context.Context, rider Actor, offerID, action string) error {
	return c.do(ctx, request{name: action + " offer", method: "POST",
		path: "/api/riders/" + rider.ID + "/offers/" + offerID + "/" + action, token: rider.Token}, nil)
}
