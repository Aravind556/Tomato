// Command sim runs a busy evening against Tomato Live: riders drive, ping and answer offers, customers order, pay
// and watch the map, restaurants cook. At the end it prints timings and checks that nothing went wrong.
//
//	go run . -riders 100 -orders 300 -duration 2m
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"math/rand/v2"
	"os"
	"os/signal"
	"sync"
	"time"

	"tomato/sim/internal/actors"
	"tomato/sim/internal/api"
	"tomato/sim/internal/geo"
	"tomato/sim/internal/report"
)

const (
	riderKmh      = 20.0
	startRadiusM  = 2000.0
	setupTimeout  = 30 * time.Second
	progressEvery = 10 * time.Second
)

// p95 limits from the PRD (section 3.11)
var budgets = map[string]time.Duration{
	"location ping":          30 * time.Millisecond,
	"place order":            150 * time.Millisecond,
	"get order":              150 * time.Millisecond,
	"change status":          150 * time.Millisecond,
	"payment webhook":        150 * time.Millisecond,
	"list offers":            150 * time.Millisecond,
	"accept offer":           150 * time.Millisecond,
	"READY -> first offer":   2 * time.Second,
	"ping -> customer's map": time.Second,
}

type options struct {
	base                                             string
	riders, restaurants, customers, orders, capacity int
	duration, drain, pingEvery                       time.Duration
	timelapse, ignore, decline                       float64
	near                                             string
}

func main() {
	var o options
	flag.StringVar(&o.base, "base", "http://localhost:8080", "address of the API")
	flag.IntVar(&o.riders, "riders", 100, "number of riders")
	flag.IntVar(&o.restaurants, "restaurants", 20, "number of restaurants")
	flag.IntVar(&o.customers, "customers", 100, "number of customers")
	flag.IntVar(&o.orders, "orders", 300, "number of orders, spread evenly over -duration")
	flag.IntVar(&o.capacity, "capacity", 2, "orders one rider can carry")
	flag.DurationVar(&o.duration, "duration", 2*time.Minute, "how long orders keep coming in")
	flag.DurationVar(&o.drain, "drain", 3*time.Minute, "how long the last orders may take after that")
	flag.DurationVar(&o.pingEvery, "ping", 5*time.Second, "time between two pings of one rider")
	flag.Float64Var(&o.timelapse, "timelapse", 40, "riders drive this many times faster than 20 km/h")
	flag.Float64Var(&o.ignore, "ignore", 0.05, "share of offers a rider leaves unanswered")
	flag.Float64Var(&o.decline, "decline", 0.05, "share of offers a rider declines")
	flag.StringVar(&o.near, "near", "", "city centre as \"lat,lng\" (default: a random place, so runs do not mix)")
	flag.Parse()

	passed, err := run(o)
	if err != nil {
		fmt.Fprintln(os.Stderr, "sim:", err)
		os.Exit(2)
	}
	if !passed {
		os.Exit(1)
	}
}

func run(o options) (passed bool, err error) {
	city, err := o.check()
	if err != nil {
		return false, err
	}
	// Ctrl+C ends ctx, and with it every goroutine of the simulation.
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()

	rep := report.New()
	client := api.New(o.base, env("PAYMENT_WEBHOOK_SECRET", "whsec_aiopen_r2_test"), rep)

	setup, cancelSetup := context.WithTimeout(ctx, setupTimeout)
	defer cancelSetup()
	admin, err := client.Login(setup, env("ADMIN_EMAIL", "admin@tomato.local"), env("ADMIN_PASSWORD", "admin123"))
	if err != nil {
		return false, fmt.Errorf("is the app running at %s? %w", o.base, err)
	}
	people, err := client.CreateActors(setup, o.riders, o.restaurants, o.customers, city, o.capacity)
	if err != nil {
		return false, err
	}
	fmt.Printf("%d riders, %d restaurants, %d customers near %.4f,%.4f: %d orders in %v, driving at %gx\n",
		o.riders, o.restaurants, o.customers, city.Lat, city.Lng, o.orders, o.duration, o.timelapse)

	// Riders and restaurants work until the last order is done; then endShift sends them home.
	shift, endShift := context.WithTimeout(ctx, o.duration+o.drain)
	defer endShift()
	var staff sync.WaitGroup
	settings := actors.RiderSettings{Speed: riderKmh / 3.6 * o.timelapse, PingEvery: o.pingEvery,
		IgnoreRate: o.ignore, DeclineRate: o.decline}
	for _, a := range people.Riders {
		rider := actors.NewRider(a, geo.RandomNear(city, startRadiusM), client, rep, settings)
		staff.Go(func() { rider.Run(shift) })
	}
	var restaurants []*actors.Restaurant
	for _, a := range people.Restaurants {
		restaurant := actors.NewRestaurant(a, client, rep)
		restaurants = append(restaurants, restaurant)
		staff.Go(func() { restaurant.Run(shift) })
	}
	go progress(shift, rep, o.orders)

	placeOrders(shift, o, people.Customers, restaurants, client, rep, admin)
	endShift()
	staff.Wait()

	if ctx.Err() != nil {
		rep.Print(os.Stdout, budgets)
		return false, errors.New("stopped by Ctrl+C, so the result above is not complete")
	}
	if delivered := rep.Get("orders delivered"); delivered != o.orders {
		rep.Problem("%d of %d orders were delivered", delivered, o.orders)
	}
	checkInvariants(ctx, client, rep, admin)
	return rep.Print(os.Stdout, budgets), nil
}

// placeOrders starts one order every duration/orders and returns when all of them are finished.
func placeOrders(ctx context.Context, o options, customers []api.Actor, restaurants []*actors.Restaurant,
	client *api.Client, rep *report.Report, admin string) {
	var orders sync.WaitGroup
	defer orders.Wait()
	ticker := time.NewTicker(o.duration / time.Duration(o.orders))
	defer ticker.Stop()
	for i := range o.orders {
		customer := actors.NewCustomer(customers[i%len(customers)], client, rep, admin)
		restaurant := restaurants[rand.IntN(len(restaurants))]
		orders.Go(func() { customer.Order(ctx, restaurant) })
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// checkInvariants asks the server itself, on top of what the simulated riders saw.
func checkInvariants(ctx context.Context, client *api.Client, rep *report.Report, admin string) {
	ctx, cancel := context.WithTimeout(ctx, setupTimeout)
	defer cancel()
	inv, err := client.Invariants(ctx, admin)
	if err != nil {
		rep.Problem("could not read the invariants: %v", err)
		return
	}
	fmt.Printf("\nserver invariants: %d double-assigned orders, %d riders over capacity\n",
		inv.DoubleAssigned, inv.RidersOverloaded)
	if inv != (api.Invariants{}) {
		rep.Problem("invariants violated: %+v", inv)
	}
}

func progress(ctx context.Context, rep *report.Report, total int) {
	start := time.Now()
	ticker := time.NewTicker(progressEvery)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			fmt.Printf("%4.0fs  placed %d/%d  accepted by a rider %d  delivered %d\n", time.Since(start).Seconds(),
				rep.Get("orders placed"), total, rep.Get("offers accepted"), rep.Get("orders delivered"))
		}
	}
}

// check validates the flags and returns the city centre.
func (o options) check() (geo.Point, error) {
	if o.riders < 1 || o.restaurants < 1 || o.customers < 1 || o.orders < 1 || o.capacity < 1 {
		return geo.Point{}, errors.New("-riders, -restaurants, -customers, -orders and -capacity must be at least 1")
	}
	if o.duration < time.Duration(o.orders) || o.drain < 0 || o.pingEvery <= 0 || o.timelapse <= 0 {
		return geo.Point{}, errors.New("-duration, -ping and -timelapse must be positive")
	}
	if o.near == "" {
		return geo.Point{Lat: rand.Float64()*80 - 40, Lng: rand.Float64()*300 - 150}, nil
	}
	var p geo.Point
	if _, err := fmt.Sscanf(o.near, "%f,%f", &p.Lat, &p.Lng); err != nil {
		return p, fmt.Errorf("-near must look like 12.97,77.59: %w", err)
	}
	return p, nil
}

func env(name, fallback string) string {
	if v := os.Getenv(name); v != "" {
		return v
	}
	return fallback
}
