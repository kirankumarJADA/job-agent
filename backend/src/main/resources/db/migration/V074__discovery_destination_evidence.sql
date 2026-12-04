-- Stage 2 FIND: employer destination evidence for aggregator listings.

-- The verified employer destination seen by each observation. A historical observation has none until its
-- source is fetched again; MATCH only accepts an aggregator job whose current URL was verified recently.
alter table job_source_observations add column application_url text;

-- Older aggregator adapters stored their own listing or referral URL as the application URL. Those jobs are
-- hidden until a later run verifies the employer's own vacancy (ingestion then clears deleted_at and stores the
-- verified URL). The aggregator URL is kept as canonical_url for provenance.
-- A job any candidate has acted on is left exactly as it is: an application, a tailored CV, a cover letter, a
-- prepared answer, an ATS analysis, a bookmark or an auto-apply decision. That history stays readable; MATCH
-- (JobRepository.findForDiscoveryMatch) no longer offers such a job to anyone new, because its URL was never
-- verified. Only listings nobody has used are hidden.
update jobs j
set canonical_url = coalesce(j.canonical_url, j.application_url),
    application_url = null,
    deleted_at = coalesce(j.deleted_at, now())
from job_sources s
where s.id = j.source_id and s.kind in ('ARBEITNOW', 'ADZUNA', 'FREEHIRE', 'TSENTA')
  and j.application_url ~* '^https?://([^/?#:]+\.)?(arbeitnow\.[a-z.]+|adzuna\.[a-z.]+|freehire\.(me|org|co\.uk)|tsenta\.com)([:/?#]|$)'
  and not exists (select 1 from applications a where a.job_id = j.id)
  and not exists (select 1 from cv_versions c where c.job_id = j.id)
  and not exists (select 1 from cover_letters l where l.job_id = j.id)
  and not exists (select 1 from application_answers q where q.job_id = j.id)
  and not exists (select 1 from resume_ats_analyses r where r.job_id = j.id)
  and not exists (select 1 from job_bookmarks b where b.job_id = j.id)
  and not exists (select 1 from auto_apply_run_items i where i.job_id = j.id);

-- Each scheduled occurrence of a source is claimed atomically; an interrupted process leaves a bounded lease.
alter table job_sources add column scheduled_owner uuid, add column scheduled_until timestamptz;

-- Tsenta removed its public job listing (https://tsenta.com/jobs answers 410 Gone since 2026-12-01) and is no
-- longer a registered adapter. Say so in each Tsenta source's health instead of leaving its last run's state.
update job_sources
set health = jsonb_build_object(
        'status', 'unavailable',
        'checked_at', to_char(now() at time zone 'utc', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
        'error', 'NOT_FOUND',
        'detail', 'Tsenta removed its public job listing (HTTP 410 Gone); the source is not polled',
        'failure_streak', failure_streak,
        'circuit', 'open')
where kind = 'TSENTA';
