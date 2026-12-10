package main

import (
	"bytes"
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"math"
	"net"
	"net/http"
	"os"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type Target struct {
	Method  string            `json:"method"`
	URL     string            `json:"url"`
	Headers map[string]string `json:"headers,omitempty"`
	Body    string            `json:"body,omitempty"`
}

type Result struct {
	Name          string         `json:"name"`
	TargetRPS     float64        `json:"target_rps"`
	DurationSec   float64        `json:"duration_sec"`
	Scheduled     int64          `json:"scheduled"`
	Completed     int64          `json:"completed"`
	Dropped       int64          `json:"dropped"`
	AchievedRPS   float64        `json:"achieved_rps"`
	StatusCounts  map[string]int `json:"status_counts"`
	DegradedCount int64          `json:"degraded_count"`
	ErrorSamples  []string       `json:"error_samples,omitempty"`
	LatencyMs     LatencySummary `json:"latency_ms"`
}

type LatencySummary struct {
	Min  float64 `json:"min"`
	Mean float64 `json:"mean"`
	P50  float64 `json:"p50"`
	P90  float64 `json:"p90"`
	P95  float64 `json:"p95"`
	P99  float64 `json:"p99"`
	P999 float64 `json:"p999"`
	Max  float64 `json:"max"`
}

func percentile(sorted []float64, p float64) float64 {
	if len(sorted) == 0 {
		return 0
	}
	idx := int(math.Ceil(p/100.0*float64(len(sorted)))) - 1
	if idx < 0 {
		idx = 0
	}
	if idx >= len(sorted) {
		idx = len(sorted) - 1
	}
	return math.Round(sorted[idx]*100) / 100
}

func main() {
	name := flag.String("name", "bench", "scenario name")
	targetsFile := flag.String("targets", "", "path to JSON array of Target")
	rps := flag.Float64("rps", 100, "target open-loop requests per second (0 = closed-loop max)")
	duration := flag.Duration("duration", 15*time.Second, "test duration")
	workers := flag.Int("workers", 200, "max concurrent workers")
	timeout := flag.Duration("timeout", 5*time.Second, "per-request timeout")
	checkPdp := flag.Bool("check-pdp", false, "check PDP JSON for degraded inventory/review")
	rotateIP := flag.Int("rotate-ips", 200, "number of simulated distinct X-Real-Ip clients (0=off)")
	flag.Parse()

	raw, err := os.ReadFile(*targetsFile)
	if err != nil {
		fmt.Fprintf(os.Stderr, "read targets: %v\n", err)
		os.Exit(1)
	}
	var targets []Target
	if err := json.Unmarshal(raw, &targets); err != nil || len(targets) == 0 {
		fmt.Fprintf(os.Stderr, "parse targets: %v\n", err)
		os.Exit(1)
	}

	transport := &http.Transport{
		DialContext: (&net.Dialer{
			Timeout:   3 * time.Second,
			KeepAlive: 60 * time.Second,
		}).DialContext,
		MaxIdleConns:        *workers * 2,
		MaxIdleConnsPerHost: *workers * 2,
		MaxConnsPerHost:     *workers * 2,
		IdleConnTimeout:     60 * time.Second,
		DisableCompression:  true,
	}
	client := &http.Client{Transport: transport, Timeout: *timeout}

	var (
		scheduled     int64
		completed     int64
		dropped       int64
		degradedCount int64
		mu            sync.Mutex
		statusCounts  = map[string]int{}
		latencies     = make([]float64, 0, int(math.Max(1000, *rps*duration.Seconds()*1.2)))
		errSamples    []string
	)

	record := func(code string, latMs float64, degraded bool, errMsg string) {
		atomic.AddInt64(&completed, 1)
		if degraded {
			atomic.AddInt64(&degradedCount, 1)
		}
		mu.Lock()
		statusCounts[code]++
		latencies = append(latencies, latMs)
		if errMsg != "" && len(errSamples) < 10 {
			errSamples = append(errSamples, errMsg)
		}
		mu.Unlock()
	}

	runID := time.Now().UnixNano()
	execOne := func(seq int64) {
		t := targets[int(seq)%len(targets)]
		var body io.Reader
		if t.Body != "" {
			body = bytes.NewBufferString(t.Body)
		}
		ctx, cancel := context.WithTimeout(context.Background(), *timeout)
		defer cancel()
		req, err := http.NewRequestWithContext(ctx, t.Method, t.URL, body)
		if err != nil {
			record("req_err", 0, false, err.Error())
			return
		}
		for k, v := range t.Headers {
			if strings.Contains(v, "{{SEQ}}") {
				v = strings.ReplaceAll(v, "{{SEQ}}", fmt.Sprintf("bench-%d-%d", runID, seq))
			}
			req.Header.Set(k, v)
		}
		if *rotateIP > 0 {
			ipIdx := int(seq) % *rotateIP
			ip := fmt.Sprintf("198.51.%d.%d", (ipIdx/250)+1, (ipIdx%250)+1)
			req.Header.Set("X-Real-Ip", ip)
			req.Header.Set("X-Forwarded-For", ip)
		}
		start := time.Now()
		resp, err := client.Do(req)
		elapsedMs := float64(time.Since(start).Microseconds()) / 1000.0
		if err != nil {
			record("net_err", elapsedMs, false, err.Error())
			return
		}
		respBody, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		degraded := false
		if *checkPdp && resp.StatusCode == 200 {
			s := string(respBody)
			if strings.Contains(s, `"status":"UNAVAILABLE"`) || strings.Contains(s, `"availability_status":"UNKNOWN"`) {
				degraded = true
			}
		}
		errMsg := ""
		if resp.StatusCode >= 400 {
			snippet := string(respBody)
			if len(snippet) > 160 {
				snippet = snippet[:160]
			}
			errMsg = fmt.Sprintf("HTTP %d: %s", resp.StatusCode, snippet)
		}
		record(fmt.Sprintf("%d", resp.StatusCode), elapsedMs, degraded, errMsg)
	}

	startWall := time.Now()
	endWall := startWall.Add(*duration)
	var wg sync.WaitGroup

	if *rps <= 0 {
		// Closed-loop saturation mode
		for w := 0; w < *workers; w++ {
			wg.Add(1)
			go func() {
				defer wg.Done()
				for time.Now().Before(endWall) {
					seq := atomic.AddInt64(&scheduled, 1) - 1
					execOne(seq)
				}
			}()
		}
		wg.Wait()
	} else {
		// Open-loop paced mode
		jobs := make(chan int64, *workers*4)
		for w := 0; w < *workers; w++ {
			wg.Add(1)
			go func() {
				defer wg.Done()
				for seq := range jobs {
					execOne(seq)
				}
			}()
		}
		intervalNs := 1e9 / *rps
		var seq int64
		for {
			targetTime := startWall.Add(time.Duration(float64(seq) * intervalNs))
			if !targetTime.Before(endWall) {
				break
			}
			now := time.Now()
			if sleep := targetTime.Sub(now); sleep > 50*time.Microsecond {
				time.Sleep(sleep)
			}
			atomic.AddInt64(&scheduled, 1)
			select {
			case jobs <- seq:
			default:
				atomic.AddInt64(&dropped, 1)
			}
			seq++
		}
		close(jobs)
		wg.Wait()
	}

	actualSec := time.Since(startWall).Seconds()
	sort.Float64s(latencies)
	var sum float64
	for _, v := range latencies {
		sum += v
	}
	mean := 0.0
	if len(latencies) > 0 {
		mean = math.Round((sum/float64(len(latencies)))*100) / 100
	}
	minV, maxV := 0.0, 0.0
	if len(latencies) > 0 {
		minV = math.Round(latencies[0]*100) / 100
		maxV = math.Round(latencies[len(latencies)-1]*100) / 100
	}

	out := Result{
		Name:          *name,
		TargetRPS:     *rps,
		DurationSec:   math.Round(actualSec*1000) / 1000,
		Scheduled:     scheduled,
		Completed:     completed,
		Dropped:       dropped,
		AchievedRPS:   math.Round((float64(completed)/actualSec)*100) / 100,
		StatusCounts:  statusCounts,
		DegradedCount: degradedCount,
		ErrorSamples:  errSamples,
		LatencyMs: LatencySummary{
			Min:  minV,
			Mean: mean,
			P50:  percentile(latencies, 50),
			P90:  percentile(latencies, 90),
			P95:  percentile(latencies, 95),
			P99:  percentile(latencies, 99),
			P999: percentile(latencies, 99.9),
			Max:  maxV,
		},
	}
	enc, _ := json.MarshalIndent(out, "", "  ")
	fmt.Println(string(enc))
}
