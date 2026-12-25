package actors

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"tomato/sim/internal/api"
	"tomato/sim/internal/geo"
	"tomato/sim/internal/report"
)

// riderAgainst returns a rider whose API answers every request with handler.
func riderAgainst(t *testing.T, handler http.HandlerFunc) (*Rider, *report.Report) {
	t.Helper()
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	rep := report.New()
	return NewRider(api.Actor{ID: "rider-1", Capacity: 2}, geo.Point{}, api.New(server.URL, "secret", rep), rep,
		RiderSettings{Speed: 1, PingEvery: time.Second}), rep
}

func refuse(status int, code string) http.HandlerFunc {
	return func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(status)
		fmt.Fprintf(w, `{"error":{"code":%q,"message":"no"}}`, code)
	}
}

var offer = api.Offer{ID: "offer-1", OrderID: "order-1"}

// An offer that has just run out is normal; any other refusal must fail the run.
func TestOnlyExpiredOffersAreANormalRefusal(t *testing.T) {
	accept := func(r *Rider) { r.accept(context.Background(), offer) }
	decline := func(r *Rider) { r.decline(context.Background(), offer) }
	for _, c := range []struct {
		name   string
		answer func(*Rider)
		status int
		code   string
		passes bool
	}{
		{"accept, taken by another rider", accept, 409, "ORDER_NOT_AVAILABLE", false},
		{"accept, expired", accept, 409, "OFFER_EXPIRED", true},
		{"accept, no free slot", accept, 409, "RIDER_AT_CAPACITY", false},
		{"accept, not found", accept, 404, "NOT_FOUND", false},
		{"decline, expired", decline, 409, "OFFER_EXPIRED", true},
		{"decline, forbidden", decline, 403, "FORBIDDEN", false},
	} {
		t.Run(c.name, func(t *testing.T) {
			rider, rep := riderAgainst(t, refuse(c.status, c.code))
			c.answer(rider)
			if passed := rep.Print(io.Discard, nil); passed != c.passes {
				t.Errorf("run passed = %v, want %v", passed, c.passes)
			}
			if len(rider.trips) != 0 {
				t.Error("a refused offer must not become a trip")
			}
		})
	}
}

// The first answer is lost after the server took the accept: the rider asks again and gets the order.
func TestAnAcceptWhoseAnswerIsLostIsRepeated(t *testing.T) {
	var calls atomic.Int32
	rider, rep := riderAgainst(t, func(w http.ResponseWriter, _ *http.Request) {
		if calls.Add(1) == 1 {
			panic(http.ErrAbortHandler) // cuts the connection
		}
		fmt.Fprint(w, `{"status":"ACCEPTED"}`)
	})
	rider.accept(context.Background(), offer)
	if calls.Load() != 2 || len(rider.trips) != 1 || rep.Get("offers accepted") != 1 {
		t.Errorf("calls = %d, trips = %d, accepted = %d; want 2, 1, 1", calls.Load(), len(rider.trips),
			rep.Get("offers accepted"))
	}
}

// A rider who ignored an offer must be refused later, because it ran out.
func TestALateAcceptThatWorksFailsTheRun(t *testing.T) {
	rider, rep := riderAgainst(t, refuse(409, "OFFER_EXPIRED"))
	rider.ignored["offer-1"] = time.Now()
	rider.tryLateAccepts(context.Background())
	if !rep.Print(io.Discard, nil) || rep.Get("late accepts refused (correct)") != 1 {
		t.Error("OFFER_EXPIRED must count as a correct refusal")
	}
	rider, rep = riderAgainst(t, func(w http.ResponseWriter, _ *http.Request) { fmt.Fprint(w, `{}`) })
	rider.ignored["offer-1"] = time.Now()
	rider.tryLateAccepts(context.Background())
	if rep.Print(io.Discard, nil) {
		t.Error("a late accept that is taken must fail the run")
	}
}

// The pickup reached the server but its answer was lost: the repeated call is refused, yet the order is picked up.
func TestAStatusChangeWhoseAnswerIsLostIsCheckedOnTheOrder(t *testing.T) {
	for orderStatus, ok := range map[string]bool{"PICKED_UP": true, "READY": false} {
		var posts atomic.Int32
		rider, _ := riderAgainst(t, func(w http.ResponseWriter, req *http.Request) {
			switch {
			case req.Method == http.MethodGet:
				fmt.Fprintf(w, `{"id":"order-1","status":%q}`, orderStatus)
			case posts.Add(1) == 1:
				panic(http.ErrAbortHandler) // cuts the connection
			default:
				refuse(409, "ILLEGAL_TRANSITION")(w, req)
			}
		})
		err := changeStatus(context.Background(), rider.client, "token", "order-1", "PICKED_UP")
		if (err == nil) != ok {
			t.Errorf("order is %s: err = %v, want success = %v", orderStatus, err, ok)
		}
	}
}

// An answer without the numbers must not look like "0 violations".
func TestMissingInvariantsAreAnError(t *testing.T) {
	rider, _ := riderAgainst(t, func(w http.ResponseWriter, _ *http.Request) { fmt.Fprint(w, `{}`) })
	if _, err := rider.client.Invariants(context.Background(), "token"); err == nil {
		t.Error("want an error when the fields are missing")
	}
}
