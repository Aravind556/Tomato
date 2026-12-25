package report

import (
	"io"
	"sync"
	"testing"
	"time"
)

func TestPercentile(t *testing.T) {
	var values []time.Duration
	for i := 1; i <= 100; i++ {
		values = append(values, time.Duration(i))
	}
	for p, want := range map[int]time.Duration{50: 50, 95: 95, 100: 100} {
		if got := percentile(values, p); got != want {
			t.Errorf("p%d = %d, want %d", p, got, want)
		}
	}
	if got := percentile([]time.Duration{7}, 95); got != 7 {
		t.Errorf("p95 of one value = %d, want 7", got)
	}
}

func TestTwoRidersForOneOrderFailTheRun(t *testing.T) {
	r := New()
	r.Assigned("order-1", "rider-a")
	r.Assigned("order-1", "rider-a") // the same rider again is an idempotent replay
	if !r.Print(io.Discard, nil) {
		t.Error("a replay by the same rider must not fail the run")
	}
	r.Assigned("order-1", "rider-b")
	if r.Print(io.Discard, nil) {
		t.Error("two riders for one order must fail the run")
	}
}

// Run with `go test -race`: it reports any access that the mutex does not cover.
func TestConcurrentCounting(t *testing.T) {
	r := New()
	var wg sync.WaitGroup
	for range 50 {
		wg.Go(func() {
			for range 100 {
				r.Count("x")
				r.Latency("y", time.Millisecond)
			}
		})
	}
	wg.Wait()
	if got := r.Get("x"); got != 5000 {
		t.Errorf("count = %d, want 5000", got)
	}
}
