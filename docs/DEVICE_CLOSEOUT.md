# Silent device closeout

Ciel prepares one compact closeout for the previous local workday at 05:55
America/New_York, giving the existing bridge time to transfer it before the
06:00 deadline. The check runs from the existing companion loop and does not
create speech, model requests, or a second scheduler.

Each device/workday is keyed by a stable report name:

`Ciel_Device_Closeout_<device>_<YYYY-MM-DD>.json`

The local state separates `generation`, `queue`, `send`, and `receiver_ack`.
The report includes the exact Eastern deadline and preparation timestamp; the
receiving bridge's timestamp, not the sender's clock, determines `on_time`.
The report is written atomically under `Ciel/finance`; the existing authenticated
memory-sync report channel transfers it when a peer is reachable. A reconnect
after the cutoff creates one bounded late catch-up for the previous workday.
Repeated loop ticks, restarts, lost acknowledgements, and duplicate transfers
reuse the same device/workday and content hash. No raw logs, prompts, provider
usage, or personal data are included.

The bridge keeps bounded receipts in `.local/device-closeout/receipts.json`.
These are local coordination metadata only; they are not a new network endpoint.
