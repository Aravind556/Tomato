package actors

import (
	"context"
	"math/rand/v2"
	"time"

	"tomato/sim/internal/api"
	"tomato/sim/internal/report"
)

// Restaurant accepts paid orders and cooks them.
type Restaurant struct {
	actor  api.Actor
	client *api.Client
	report *report.Report
	Orders chan string // ids of paid orders
}

func NewRestaurant(actor api.Actor, c *api.Client, r *report.Report) *Restaurant {
	return &Restaurant{actor: actor, client: c, report: r, Orders: make(chan string, 100)}
}

// Run takes orders until ctx ends. Every order cooks in its own goroutine, so a slow one holds up nobody.
func (r *Restaurant) Run(ctx context.Context) {
	for {
		select {
		case <-ctx.Done():
			return
		case id := <-r.Orders:
			go r.cook(ctx, id)
		}
	}
}

func (r *Restaurant) cook(ctx context.Context, orderID string) {
	for _, step := range []struct {
		status   string
		min, max time.Duration
	}{
		{"ACCEPTED", 300 * time.Millisecond, 1500 * time.Millisecond},
		{"READY", 2 * time.Second, 5 * time.Second},
	} {
		if !sleep(ctx, step.min+rand.N(step.max-step.min)) {
			return
		}
		err := changeStatus(ctx, r.client, r.actor.Token, orderID, step.status)
		if err != nil {
			if ctx.Err() == nil {
				r.report.Problem("restaurant could not set order %s to %s: %v", orderID, step.status, err)
			}
			return
		}
	}
}

// changeStatus moves an order on. When an answer got lost, the change may have happened, and repeating it is an
// illegal transition: then the order itself tells whether it is where we want it.
func changeStatus(ctx context.Context, client *api.Client, token, orderID, status string) error {
	answerLost := false
	return retry(ctx, func() error {
		err := client.SetStatus(ctx, token, orderID, status)
		if answerLost && api.Code(err) == "ILLEGAL_TRANSITION" {
			if order, getErr := client.GetOrder(ctx, token, orderID); getErr == nil && order.Status == status {
				return nil
			}
		}
		if err != nil && api.Code(err) == "" {
			answerLost = true
		}
		return err
	})
}

// retry repeats a call that failed for a passing reason, up to 4 times with a growing pause.
func retry(ctx context.Context, call func() error) error {
	pause := 250 * time.Millisecond
	for attempt := 1; ; attempt++ {
		err := call()
		if err == nil || !api.Retryable(err) || attempt == 4 || !sleep(ctx, pause) {
			return err
		}
		pause *= 2
	}
}
