package actors

import (
	"context"
	"crypto/rand"
	"encoding/json"
	mathrand "math/rand/v2"
	"time"

	"tomato/sim/internal/api"
	"tomato/sim/internal/report"
)

const (
	replayRate         = 0.10 // share of orders sent twice with the same Idempotency-Key
	duplicatePayRate   = 0.10 // share of payment events delivered twice
	reconnectTrackerIn = time.Second
)

// Customer places orders and watches them arrive.
type Customer struct {
	actor  api.Actor
	client *api.Client
	report *report.Report
	admin  string // admin token: only admins see every offer in an order's timeline
}

func NewCustomer(actor api.Actor, c *api.Client, r *report.Report, adminToken string) *Customer {
	return &Customer{actor: actor, client: c, report: r, admin: adminToken}
}

// Order goes through one whole order: place, pay, hand it to the restaurant, watch it until it is delivered.
func (c *Customer) Order(ctx context.Context, restaurant *Restaurant) {
	order, ok := c.place(ctx, restaurant.actor.ID)
	if !ok {
		return
	}
	c.report.Count("orders placed")
	if order.Surge > 1 {
		c.report.Count("orders with surge pricing")
	}
	if !c.pay(ctx, order) {
		return
	}
	select {
	case restaurant.Orders <- order.ID:
	case <-ctx.Done():
		return
	}
	switch status := c.watch(ctx, order.ID); status {
	case "DELIVERED":
		c.report.Count("orders delivered")
		c.measureDispatch(ctx, order.ID)
	default:
		c.report.Problem("order %s was not delivered in time, last status seen: %q", order.ID, status)
	}
}

func (c *Customer) place(ctx context.Context, restaurantID string) (api.Order, bool) {
	key := "sim-" + rand.Text()
	var order api.Order
	place := func() (err error) {
		order, err = c.client.PlaceOrder(ctx, c.actor.Token, key, restaurantID)
		return err
	}
	if err := retry(ctx, place); err != nil {
		c.report.Problem("could not place an order: %v", err)
		return order, false
	}
	if mathrand.Float64() < replayRate {
		first := order.ID
		if err := retry(ctx, place); err != nil {
			c.report.Problem("replay of order %s failed: %v", first, err)
			return order, false
		}
		if order.ID != first {
			c.report.Problem("same Idempotency-Key, two orders: %s and %s", first, order.ID)
		}
		c.report.Count("order replays, same order back")
	}
	return order, true
}

func (c *Customer) pay(ctx context.Context, order api.Order) bool {
	eventID := "evt_sim_" + rand.Text()
	send := func() (duplicate bool, err error) {
		err = retry(ctx, func() (err error) {
			duplicate, err = c.client.Pay(ctx, eventID, order)
			return err
		})
		return duplicate, err
	}
	if _, err := send(); err != nil {
		c.report.Problem("payment of order %s failed: %v", order.ID, err)
		return false
	}
	if mathrand.Float64() < duplicatePayRate {
		if duplicate, err := send(); err != nil || !duplicate {
			c.report.Problem("second delivery of payment %s: want duplicate=true, got %v, %v", eventID, duplicate, err)
		} else {
			c.report.Count("duplicate payments ignored")
		}
	}
	return true
}

// watch follows the live stream until the order is finished and returns the last status it saw. A broken
// stream is opened again: the API then starts with a snapshot, so nothing is missed.
func (c *Customer) watch(ctx context.Context, orderID string) string {
	status := ""
	for {
		_ = c.client.Track(ctx, c.actor.Token, orderID, func(event, data string) {
			c.report.Count("stream event: " + event)
			var body struct {
				Status string
				TS     int64 // epoch ms the rider put into the ping
			}
			if err := json.Unmarshal([]byte(data), &body); err != nil {
				c.report.Problem("stream of order %s: %s event is not JSON: %v", orderID, event, err)
				return
			}
			if body.Status != "" {
				status = body.Status
			}
			if event == "location" && body.TS > 0 {
				c.report.Latency("ping -> customer's map", time.Since(time.UnixMilli(body.TS)))
			}
		})
		if status == "DELIVERED" || status == "CANCELLED" || ctx.Err() != nil {
			return status
		}
		c.report.Count("stream reconnects") // also when the server ended the stream before the order was finished
		if !sleep(ctx, reconnectTrackerIn) {
			return status
		}
	}
}

// measureDispatch reads the finished order's timeline: how long after READY did the first offer go out, and
// how long until a rider had it? These are the server's own timestamps.
func (c *Customer) measureDispatch(ctx context.Context, orderID string) {
	order, err := c.client.GetOrder(ctx, c.admin, orderID)
	if err != nil {
		c.report.Count("timelines not read")
		return
	}
	var ready, offered, assigned time.Time
	for _, e := range order.Timeline {
		switch {
		case e.Type == "STATUS_CHANGED" && e.ToStatus == "READY":
			ready = e.At
		case e.Type == "OFFER_CREATED" && offered.IsZero():
			offered = e.At
		case e.Type == "RIDER_ASSIGNED":
			assigned = e.At
		}
	}
	if ready.IsZero() || offered.IsZero() || assigned.IsZero() {
		c.report.Problem("order %s was delivered, but its timeline misses READY, OFFER_CREATED or RIDER_ASSIGNED",
			orderID)
		return
	}
	c.report.Latency("READY -> first offer", offered.Sub(ready))
	c.report.Latency("READY -> rider assigned", assigned.Sub(ready))
}
