# Monitoring examples

Starting points for watching an engine through its Prometheus endpoint, `GET /metrics`.
Operating notes and what to do per alert: runbook section
[14. Monitoring](../../docs/runbook-central-instance.md#14-monitoring-prometheus--grafana).

| File | What it is |
|---|---|
| [`prometheus-scrape.yml`](prometheus-scrape.yml) | A `scrape_configs` job and a `rule_files` entry to merge into `prometheus.yml`. Holds a placeholder key-file path only. |
| [`svod-alerts.yml`](svod-alerts.yml) | Alert rules, one group `svod`. The thresholds are documented starting values, not tuned numbers. |
| [`svod-grafana-dashboard.json`](svod-grafana-dashboard.json) | A Grafana dashboard with a `vault` variable. Import it in Grafana (Dashboards → New → Import) and pick your Prometheus data source for `DS_PROMETHEUS`. It has not been tested against a live Grafana. |

On a shared engine (`localAdmin=false`) `/metrics` needs the App API key of an admin user.

Some series are not always there:

- `svod_sync_held_seconds` and `svod_sync_out_of_sync_seconds` appear only when the engine runs sync for a vault.
- `svod_mcp_live_sessions` appears only when the engine serves MCP.

Write latency is exposed as an average (cumulative since engine start) and a maximum, not as a histogram, so there are no quantiles.

`MonitoringExamplesTest` checks that every `svod_*` metric these files use is one `/metrics` emits.
