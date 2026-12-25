// Package report collects what happens during a run and prints the verdict.
package report

import (
	"fmt"
	"io"
	"maps"
	"slices"
	"sync"
	"time"
)

const maxProblemsShown = 15

// Report is shared by every goroutine of the simulation; the mutex guards all fields below it.
type Report struct {
	mu        sync.Mutex
	latencies map[string][]time.Duration
	counts    map[string]int
	riderOf   map[string]string // order id -> the rider that got it
	problems  []string
}

func New() *Report {
	return &Report{
		latencies: map[string][]time.Duration{},
		counts:    map[string]int{},
		riderOf:   map[string]string{},
	}
}

// Latency records how long one thing took.
func (r *Report) Latency(name string, d time.Duration) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.latencies[name] = append(r.latencies[name], d)
}

// Count adds one to a counter.
func (r *Report) Count(name string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.counts[name]++
}

// Get reads a counter.
func (r *Report) Get(name string) int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.counts[name]
}

// Problem records something that must never happen. One problem fails the run.
func (r *Report) Problem(format string, args ...any) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.problems = append(r.problems, fmt.Sprintf(format, args...))
}

// Assigned notes which rider got an order. Two different riders for one order is the bug the whole
// dispatch design exists to prevent, so the simulator checks it from the outside too.
func (r *Report) Assigned(orderID, riderID string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if other, taken := r.riderOf[orderID]; taken && other != riderID {
		r.problems = append(r.problems, fmt.Sprintf("order %s was given to riders %s AND %s", orderID, other, riderID))
	}
	r.riderOf[orderID] = riderID
}

// percentile of an ascending, non-empty list: the smallest value that is >= p percent of all values.
func percentile(sorted []time.Duration, p int) time.Duration {
	rank := (len(sorted)*p + 99) / 100 // rounded up
	return sorted[max(rank, 1)-1]
}

// Print writes the summary. budgets are p95 limits per latency name; going over one is shown, but only a
// problem fails the run, because timings depend on the machine. It returns true when there was no problem.
func (r *Report) Print(w io.Writer, budgets map[string]time.Duration) bool {
	r.mu.Lock()
	defer r.mu.Unlock()

	fmt.Fprintf(w, "\n%-28s %7s %10s %10s %10s   %s\n", "TIMINGS", "count", "p50", "p95", "max", "p95 budget")
	for _, name := range slices.Sorted(maps.Keys(r.latencies)) {
		values := slices.Sorted(slices.Values(r.latencies[name]))
		p95 := percentile(values, 95)
		verdict := ""
		if budget, ok := budgets[name]; ok {
			verdict = fmt.Sprintf("%v ok", budget)
			if p95 >= budget {
				verdict = fmt.Sprintf("%v OVER", budget)
			}
		}
		fmt.Fprintf(w, "%-28s %7d %10s %10s %10s   %s\n", name, len(values), short(percentile(values, 50)),
			short(p95), short(values[len(values)-1]), verdict)
	}

	fmt.Fprintf(w, "\nCOUNTS\n")
	for _, name := range slices.Sorted(maps.Keys(r.counts)) {
		fmt.Fprintf(w, "  %-40s %7d\n", name, r.counts[name])
	}

	if len(r.problems) == 0 {
		fmt.Fprintf(w, "\nPASS: no problems found\n")
		return true
	}
	fmt.Fprintf(w, "\nFAIL: %d problem(s)\n", len(r.problems))
	for _, p := range r.problems[:min(len(r.problems), maxProblemsShown)] {
		fmt.Fprintf(w, "  - %s\n", p)
	}
	if hidden := len(r.problems) - maxProblemsShown; hidden > 0 {
		fmt.Fprintf(w, "  ... and %d more\n", hidden)
	}
	return false
}

func short(d time.Duration) string {
	if d >= time.Second {
		return d.Round(10 * time.Millisecond).String()
	}
	return d.Round(100 * time.Microsecond).String()
}
