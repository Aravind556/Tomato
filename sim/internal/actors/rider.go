// Package actors has the people of the simulation: riders, restaurants and customers.
package actors

import (
	"context"
	"math/rand/v2"
	"time"

	"tomato/sim/internal/api"
	"tomato/sim/internal/geo"
	"tomato/sim/internal/report"
)

const (
	stepEvery = time.Second // how often a rider moves and looks for offers
	// An offer lives 30 s. A rider who ignored one tries to accept it this long after first seeing it.
	lateAfter = 32 * time.Second
	idleSpeed = 3.0 // m/s, a rider without orders strolls around
)

// RiderSettings are the same for every rider.
type RiderSettings struct {
	Speed       float64 // m/s, already multiplied by the time-lapse factor
	PingEvery   time.Duration
	IgnoreRate  float64 // share of offers left unanswered
	DeclineRate float64
}

// trip is one order the rider carries.
type trip struct {
	orderID         string
	pickup, dropoff geo.Point
	pickedUp        bool
}

// next is where the rider must go for this order now.
func (t *trip) next() geo.Point {
	if t.pickedUp {
		return t.dropoff
	}
	return t.pickup
}

// Rider is driven by one goroutine (Run), so its fields need no lock.
type Rider struct {
	actor    api.Actor
	client   *api.Client
	report   *report.Report
	settings RiderSettings

	pos     geo.Point
	trips   []*trip
	settled map[string]bool      // offers already accepted, declined or ignored
	ignored map[string]time.Time // offer -> when to try the late accept
}

func NewRider(actor api.Actor, start geo.Point, c *api.Client, r *report.Report, s RiderSettings) *Rider {
	return &Rider{actor: actor, client: c, report: r, settings: s, pos: start,
		settled: map[string]bool{}, ignored: map[string]time.Time{}}
}

// Run is the rider's whole life: move and look for offers every second, ping every few seconds, until ctx ends.
func (r *Rider) Run(ctx context.Context) {
	// Riders start at different moments, so their pings are spread out like in real life.
	if !sleep(ctx, rand.N(r.settings.PingEvery)) {
		return
	}
	r.ping(ctx)
	pings := time.NewTicker(r.settings.PingEvery)
	defer pings.Stop()
	steps := time.NewTicker(stepEvery)
	defer steps.Stop()

	last := time.Now()
	for {
		select {
		case <-ctx.Done():
			return
		case <-pings.C:
			r.ping(ctx)
		case <-steps.C:
			now := time.Now()
			r.move(ctx, now.Sub(last))
			last = now
			r.answerOffers(ctx)
			r.tryLateAccepts(ctx)
		}
	}
}

func (r *Rider) ping(ctx context.Context) {
	err := r.client.Ping(ctx, r.actor, r.pos, time.Now())
	if err == nil || ctx.Err() != nil {
		return
	}
	r.report.Count("failed pings") // the next one is only seconds away
	if !api.Retryable(err) {
		r.report.Problem("ping of rider %s: %v", r.actor.ID, err)
	}
}

// move spends the elapsed time driving. Reaching a stop does not end the move: what is left of the distance
// goes into the next leg.
func (r *Rider) move(ctx context.Context, elapsed time.Duration) {
	if len(r.trips) == 0 {
		r.pos = geo.RandomNear(r.pos, idleSpeed*elapsed.Seconds())
		return
	}
	meters := r.settings.Speed * elapsed.Seconds()
	for meters > 0 && len(r.trips) > 0 {
		i := r.nearestStop()
		r.pos, meters = geo.Move(r.pos, r.trips[i].next(), meters)
		if r.pos != r.trips[i].next() {
			return // still on the way
		}
		if !r.arrive(ctx, i) {
			return // the API did not take it: try again at the next step
		}
	}
}

// nearestStop is the index of the trip whose next stop is closest: a simple but sensible route for a batch.
func (r *Rider) nearestStop() int {
	best := 0
	for i, t := range r.trips {
		if geo.Distance(r.pos, t.next()) < geo.Distance(r.pos, r.trips[best].next()) {
			best = i
		}
	}
	return best
}

// arrive reports the pickup or delivery. It returns false when the call should be repeated.
func (r *Rider) arrive(ctx context.Context, i int) bool {
	t := r.trips[i]
	status := "PICKED_UP"
	if t.pickedUp {
		status = "DELIVERED"
	}
	err := changeStatus(ctx, r.client, r.actor.Token, t.orderID, status)
	if err != nil {
		if ctx.Err() != nil || api.Retryable(err) {
			return false
		}
		r.report.Problem("rider %s could not set order %s to %s: %v", r.actor.ID, t.orderID, status, err)
	}
	if err != nil || t.pickedUp {
		r.trips = append(r.trips[:i], r.trips[i+1:]...) // delivered (or lost): remove trip i
	} else {
		t.pickedUp = true
	}
	return true
}

func (r *Rider) answerOffers(ctx context.Context) {
	offers, err := r.client.Offers(ctx, r.actor)
	if err != nil {
		return
	}
	for _, offer := range offers {
		if r.settled[offer.ID] {
			continue
		}
		switch dice := rand.Float64(); {
		case dice < r.settings.IgnoreRate:
			r.settled[offer.ID] = true
			r.ignored[offer.ID] = time.Now().Add(lateAfter)
			r.report.Count("offers ignored on purpose")
		case dice < r.settings.IgnoreRate+r.settings.DeclineRate:
			r.decline(ctx, offer)
		default:
			r.accept(ctx, offer)
		}
	}
}

func (r *Rider) decline(ctx context.Context, offer api.Offer) {
	err := r.client.Answer(ctx, r.actor, offer.ID, "decline")
	if err != nil {
		if !api.Retryable(err) {
			r.settled[offer.ID] = true
			r.refused("decline", offer, err)
		}
		return
	}
	r.settled[offer.ID] = true
	r.report.Count("offers declined on purpose")
}

func (r *Rider) accept(ctx context.Context, offer api.Offer) {
	// Repeated at once when the answer got lost: an accepted offer is no longer listed, so the rider would never
	// learn about the order. Accepting twice is safe.
	err := retry(ctx, func() error { return r.client.Answer(ctx, r.actor, offer.ID, "accept") })
	if err != nil {
		if !api.Retryable(err) {
			r.settled[offer.ID] = true
			r.refused("accept", offer, err)
		}
		return
	}
	r.settled[offer.ID] = true
	r.report.Assigned(offer.OrderID, r.actor.ID)
	r.report.Count("offers accepted")
	if offer.Batched {
		r.report.Count("batched assignments")
	}
	r.trips = append(r.trips, &trip{orderID: offer.OrderID, pickup: offer.Pickup, dropoff: offer.Dropoff})
	if len(r.trips) > r.actor.Capacity {
		r.report.Problem("rider %s carries %d orders, capacity is %d", r.actor.ID, len(r.trips), r.actor.Capacity)
	}
}

// refused counts an answer the API turned down. Running out a moment ago is normal. Any other code (taken
// by another rider, no free slot, not found) means that the API offered something it should not have.
func (r *Rider) refused(action string, offer api.Offer, err error) {
	if code := api.Code(err); code == "OFFER_EXPIRED" {
		r.report.Count(action + " refused: " + code)
		return
	}
	r.report.Problem("rider %s could not %s offer %s of order %s: %v", r.actor.ID, action, offer.ID, offer.OrderID, err)
}

// tryLateAccepts accepts offers that ran out while the rider ignored them. The API must refuse every one.
func (r *Rider) tryLateAccepts(ctx context.Context) {
	for offerID, due := range r.ignored {
		if time.Now().Before(due) {
			continue
		}
		err := r.client.Answer(ctx, r.actor, offerID, "accept")
		if err != nil && api.Retryable(err) {
			continue
		}
		delete(r.ignored, offerID)
		if api.Code(err) == "OFFER_EXPIRED" {
			r.report.Count("late accepts refused (correct)")
		} else {
			r.report.Problem("late accept of offer %s: want 409 OFFER_EXPIRED, got %v",
				offerID, err)
		}
	}
}

// sleep waits for d; it returns false when ctx ended first.
func sleep(ctx context.Context, d time.Duration) bool {
	select {
	case <-ctx.Done():
		return false
	case <-time.After(d):
		return true
	}
}
