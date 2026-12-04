-- Listing touches update last_seen_at. Only a fresh detail ingestion renews last_detail_at.
alter table job_source_observations add column last_detail_at timestamptz;
alter table job_source_observations alter column last_detail_at set default now();
