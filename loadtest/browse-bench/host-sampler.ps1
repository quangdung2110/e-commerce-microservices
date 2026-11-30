# Samples the Windows host while a benchmark runs: paging and disk queue (a host that pages the WSL VM stalls every container
# for 0.3-3 s and looks like a service fault) plus CPU. Appends "epoch_seconds,pages_input_per_s,disk_queue,cpu_percent".
# Stops when the stop file appears. Started by scripts/ci/browse-ccu-bench.sh.
param(
  [Parameter(Mandatory = $true)][string]$OutFile,
  [Parameter(Mandatory = $true)][string]$StopFile,
  [int]$IntervalSec = 5
)
$counters = @('\Memory\Pages Input/sec', '\PhysicalDisk(_Total)\Avg. Disk Queue Length', '\Processor(_Total)\% Processor Time')
while (-not (Test-Path -LiteralPath $StopFile)) {
  try {
    $samples = (Get-Counter -Counter $counters -ErrorAction Stop).CounterSamples
    $now = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    # Invariant culture and F formats: no thousands separator or decimal comma may leak into the CSV.
    $line = [string]::Format([Globalization.CultureInfo]::InvariantCulture, '{0},{1:F1},{2:F2},{3:F1}', $now,
      $samples[0].CookedValue, $samples[1].CookedValue, $samples[2].CookedValue)
    Add-Content -LiteralPath $OutFile -Value $line -Encoding ascii
  } catch {
    Add-Content -LiteralPath $OutFile -Value ('{0},NA,NA,NA' -f [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()) -Encoding ascii
  }
  Start-Sleep -Seconds $IntervalSec
}
