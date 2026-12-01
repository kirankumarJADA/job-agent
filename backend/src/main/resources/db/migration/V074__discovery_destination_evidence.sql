-- A historical observation has no resolution evidence until its source is fetched again.
alter table job_source_observations add column application_url text;

-- Older aggregator adapters copied listing/referral URLs into the application field.
-- Keep their original URL and observations for reconciliation on the next successful run.
update jobs j
set canonical_url = coalesce(j.canonical_url, j.application_url),
    application_url = null,
    deleted_at = coalesce(j.deleted_at, now())
from job_sources s
where s.id = j.source_id and s.kind in ('ARBEITNOW', 'ADZUNA', 'FREEHIRE', 'TSENTA')
  and j.application_url ~* '^https?://([^/?#:]+\.)?(arbeitnow\.[a-z.]+|adzuna\.[a-z.]+|freehire\.(me|org|co\.uk)|tsenta\.com)([:/?#]|$)';


-- Each scheduled occurrence is claimed atomically. An interrupted process leaves a bounded lease.
alter table job_sources add column scheduled_owner uuid, add column scheduled_until timestamptz;
