export interface User {
  id: string;
  email: string;
  displayName: string;
  role?: string;
  isOperator?: boolean;
}

/**
 * A posting as the CANDIDATE sees it (GET /jobs, GET /jobs/{id}).
 *
 * Source hiding (Phase 8.2.5): the API deliberately omits which website, ATS
 * platform or aggregator surfaced the posting — no source id/name/kind, no
 * source external id, no discovery (canonical) URL. Do not add those fields
 * back here; provenance belongs to the operational Sources view only.
 */
export interface Job {
  id: string;
  company_id?: string;
  company_name_raw?: string;
  title: string;
  location_raw?: string;
  city?: string;
  country?: string;
  remote_type?: 'REMOTE' | 'HYBRID' | 'ONSITE' | 'UNKNOWN';
  employment_type?: string;
  experience_level?: string;
  salary_min?: number;
  salary_max?: number;
  salary_currency?: string;
  salary_period?: string;
  description_text: string;
  skills_extracted: string[];
  /** The employer's own application page (never an aggregator URL). */
  application_url?: string;
  posted_at?: string;
  posted_date_source?: 'EXPLICIT' | 'INFERRED' | 'UNKNOWN';
  status: 'DISCOVERED' | 'FILTERED_OUT' | 'ANALYSED' | 'SCORED' | 'DECIDED' | 'ARCHIVED' | 'PIPELINE_ERROR';
  first_seen_at: string;
  last_seen_at: string;
  /** Not seen by discovery for 30+ days (same rule the review queue uses to block approval). */
  stale?: boolean;
  /** Soft-deleted from the catalogue; only ever true on the detail endpoint. */
  removed?: boolean;
  /** The signed-in candidate's own match; null when this candidate has not scored the posting. */
  match_score?: number | null;
  match_recommendation?: 'APPLY' | 'REVIEW' | 'SKIP' | 'FILTERED_OUT' | null;
  match_breakdown?: MatchBreakdown | null;
  bookmarked?: boolean;
}

/** One factor exactly as it entered the stored score (JobMatchService#breakdownJson). */
export interface MatchFactor {
  key: string;
  label: string;
  weight: number;
  applied: boolean;
  /** 0-100 when applied, otherwise null. */
  score: number | null;
  /** Exact 0-1 value when applied. */
  value?: number | null;
  basis: string;
}

/** A hard-filter reason recorded when a job was filtered out for this candidate. */
export interface FilterReason {
  criterion: string;
  expected?: string;
  actual?: string;
  message: string;
}

export interface MatchBreakdown {
  /** The stored score's factors and formula (current matches); older stored matches lack these. */
  factors?: MatchFactor[];
  formula?: string;
  filtered_out?: boolean;
  /** Hard-filter reasons (FILTERED_OUT) or search-targeting reasons (strings). */
  reasons?: Array<FilterReason | string>;
  excluded_by_search_targeting?: boolean;
  /** Each matched posting skill and the CONFIRMED profile skill it matched (never an AI similarity judgement). */
  skill_matches?: Array<{ posting_skill: string; confirmed_skill: string; how: 'EXACT' | 'SYNONYM' }>;
  /** How skills are matched, stated by the server. */
  skill_matching?: string;
  skill_overlap?: number;
  remote_fit?: number;
  salary_fit?: number;
  // Robin x Tsenta continuation: the three categories the seven-category
  // scoringWeights contract added beyond the original three factors.
  // Each is 0-100 whenever reported, but only actually weighed into
  // `score` when `applicable[<category>]` is true — see
  // JobMatchService#evaluateMatch: an unset candidate preference
  // excludes a category entirely rather than scoring it neutral.
  experience_fit?: number;
  visa_fit?: number;
  location_fit?: number;
  weights?: Record<string, number>;
  applicable?: Record<string, boolean>;
  thresholds?: { apply: number; review: number };
  matched_skills?: string[];
  missing_skills?: string[];
  highlights?: string[];
  concerns?: string[];
  why?: string;
  decision?: string;
  stage_scores?: Record<string, number>;
  rerank_narrative?: string;
}

export interface SearchPlan {
  id: string;
  profileId?: string;
  profile_id?: string;
  name: string;
  targetTitles: string[];
  target_titles?: string[];
  queryFacets: Record<string, any>;
  query_facets?: Record<string, any>;
  targetSources: string[];
  target_sources?: string[];
  searchFrequency: 'HOURLY' | 'DAILY' | 'WEEKLY' | 'MANUAL';
  search_frequency?: 'HOURLY' | 'DAILY' | 'WEEKLY' | 'MANUAL';
  maxResultsPerRun: number;
  max_results_per_run?: number;
  active: boolean;
  lastRunAt?: string | null;
  last_run_at?: string | null;
  lastExecutionStatus?: 'SUCCESS' | 'FAILED' | 'PARTIAL' | 'RUNNING' | 'SKIPPED' | null;
  last_execution_status?: 'SUCCESS' | 'FAILED' | 'PARTIAL' | 'RUNNING' | 'SKIPPED' | null;
  lastExecutionError?: string | null;
  last_execution_error?: string | null;
  lastExecutionResults?: number;
  last_execution_results?: number;
  createdAt?: string;
  created_at?: string;
  updatedAt?: string;
  updated_at?: string;
}

export interface ExpandedQueryPlan {
  searchPlanId: string;
  planName: string;
  originalTitles: string[];
  expandedTitles: string[];
  primaryKeywords: string[];
  negativeKeywords: string[];
  targetLocations: string[];
  remoteTypes: string[];
  seniorityLevels: string[];
  targetSources: string[];
  maxResults: number;
}

export interface SearchPlanExecutionSummary {
  searchPlanId: string;
  planName: string;
  status: 'SUCCESS' | 'PARTIAL' | 'FAILED' | 'SKIPPED' | 'QUEUED' | 'ACCEPTED';
  sourcesQueried: number;
  sourcesSucceeded: number;
  sourcesFailed: number;
  jobsIngested: number;
  jobsMatched: number;
  errors: string[];
  notes: string[];
  expandedQuery?: ExpandedQueryPlan;
  providerFacetSupport?: Record<string, string>;
  executionId?: string;
  statusUrl?: string;
}

export interface JobDetailResponse {
  job: Job;
  analysis: {
    sponsorship?: {
      status: string;
      confidence: number;
      reason: string;
      evidence: Array<{ type: string; snippet?: string; locator?: string }>;
    };
    summary?: string;
    match_explanation?: string;
    skills_required?: Record<string, string[]>;
  } | null;
  // The CALLER's own match decision (job_matches), including the persisted
  // explanation of why the score came out the way it did.
  match: {
    score: number;
    recommendation: 'APPLY' | 'REVIEW' | 'SKIP' | 'FILTERED_OUT';
    breakdown: MatchBreakdown | null;
    scored_at: string;
  } | null;
  decision_trace: Array<{ step: string; outcome: string; reason?: string }>;
}

/**
 * profiles.work_eligibility as stored. Written in camelCase by the API (visaStatus, rightToWork) and in snake_case by
 * older data (visa_status, right_to_work_uk); any key may be absent, which means the candidate has not stated it.
 */
export interface WorkEligibility {
  visaStatus?: string;
  rightToWork?: boolean;
  visa_status?: string;
  right_to_work_uk?: boolean;
  [key: string]: unknown;
}

/** READ-ONLY execution package: Robin's per-field form decision record. */
/**
 * GET /automation/plans/{id}/package. A GREENHOUSE plan's package is
 * ExecutionPackageService.ExecutionPackage (candidate, fields, humanRequired, ...).
 * Every other plan type returns its stored package verbatim, which has none of
 * those: UNIVERSAL carries the candidate facts as `profileFacts`, and the
 * ASHBY/LEVER/WORKDAY/ZOHO_RECRUIT packages carry only documents.
 */
export interface AutomationPackageView {
  planId?: string;
  applicationId?: string;
  jobId?: string;
  expectedUrl?: string;
  candidate?: { email: string; fullName: string; phone: string; location: string };
  profileFacts?: { email?: string; fullName?: string; phone?: string; location?: string };
  cv?: { versionId: string; sha256: string; fileName: string } | null;
  coverLetter?: { versionId: string; sha256: string; fileName: string } | null;
  artifacts?: Array<{ kind: string; versionId: string; sha256: string; fileName: string }>;
  answers?: Array<{ questionText: string; answerText: string; source: string }>;
  fields?: Array<{
    key: string | null;
    label: string;
    htmlType: string;
    required: boolean;
    classification: string;
    valueSource: string;
    value: string;
    reason: string;
  }>;
  /** ExecutionPackage.humanRequired (REQUIRES_HUMAN and HARD_STOP fields). */
  humanRequired?: Array<{ key: string; label: string; classification: string; reason: string }>;
  unsupported?: Array<{ key: string; label: string; classification: string; reason: string }>;
  requiredGaps?: Array<{ key: string; label: string; classification: string; reason: string }>;
  safetyContract?: string;
}

/**
 * Robin x Tsenta continuation: one field Robin either filled or still needs
 * from the candidate on a Zoho Recruit application form, as reported by
 * `worker/src/zoho_recruit.js`'s classification — `category` is one of
 * `ZohoFieldCategory` (IDENTITY_FIRST_NAME, RESUME_UPLOAD, REQUIRES_HUMAN, …).
 */
export interface ZohoRecruitField {
  label: string | null;
  category: string;
  required?: boolean;
}

/**
 * Honest document-upload state (Robin x Tsenta hardening) — mirrors
 * `worker/src/zoho_recruit.js`'s `ZohoDocumentUploadState`. A successful
 * `setInputFiles` call only proves the file was selected into the browser's
 * own form; it is never proof the employer's server received or stored it,
 * and this adapter never submits, so `ATTACHED` — not `CONFIRMED` — is the
 * actual terminal state every successful attempt reaches today. `CONFIRMED`
 * is reserved for a future, separately verified employer-side signal; no
 * code in this adapter produces it yet.
 */
export type ZohoDocumentUploadState = 'NO_FIELD' | 'NO_ARTIFACT' | 'REJECTED' | 'ATTACHED' | 'CONFIRMED';

/**
 * The structured outcome a ZOHO_RECRUIT plan's one real worker step reports
 * back, persisted verbatim in the automation plan's `result` column (see
 * `AutomationController#complete`). This plan type never reaches SUBMITTED —
 * every successful run ends AWAITING_APPROVAL, with this payload explaining
 * exactly what Robin filled, what still needs the candidate, and why.
 */
export interface ZohoRecruitOutcome {
  type: 'ZOHO_RECRUIT_OUTCOME';
  planType: 'ZOHO_RECRUIT';
  filled: ZohoRecruitField[];
  requiredGaps: ZohoRecruitField[];
  fields?: ZohoRecruitField[];
  resumeUploadState: ZohoDocumentUploadState;
  resumeUploadReason?: string | null;
  coverLetterUploadState?: ZohoDocumentUploadState;
  coverLetterUploadReason?: string | null;
  formFound?: boolean;
  applicationUrl?: string | null;
}

/**
 * Phase 6: one field Robin either filled or still needs from the candidate
 * on a Lever application form, as reported by the backend-computed field
 * list (`LeverFieldMapper`/`LeverExecutionPlanService`) and executed by
 * `worker/src/lever.js`.
 */
export interface LeverField {
  key: string;
  label: string | null;
}

/**
 * The structured outcome a LEVER plan's one real worker step reports back,
 * persisted verbatim in the automation plan's `result` column. Mirrors
 * {@link ZohoRecruitOutcome}'s shape and the same honesty rule: `ATTACHED`
 * only proves the résumé file was selected into the browser's own form, not
 * that the employer's server received it — this adapter never submits, so
 * every successful run ends AWAITING_APPROVAL, never SUBMITTED.
 */
export interface LeverOutcome {
  type: 'LEVER_OUTCOME';
  planType: 'LEVER';
  filled: LeverField[];
  requiredGaps: LeverField[];
  fields?: Array<{ key: string; label: string | null; classification: string; required: boolean }>;
  resumeUploadState: 'NO_FIELD' | 'NO_ARTIFACT' | 'REJECTED' | 'ATTACHED';
  resumeUploadReason?: string | null;
  formFound?: boolean;
  applicationUrl?: string | null;
}

/**
 * Persisted alongside a FAILED/BLOCKED_ANTI_BOT outcome (see `worker.js`'s
 * poll-loop catch block) so the review panel can show the candidate the real
 * reason preparation stopped — a lost lease, a CAPTCHA, a thrown error —
 * instead of a bare "failed" with nothing to act on.
 */
export interface PlanErrorResult {
  type: 'PLAN_ERROR';
  outcome: 'FAILED' | 'BLOCKED_ANTI_BOT';
  reason?: string | null;
  message: string;
}

/**
 * Phase 7: the structured outcome a WORKDAY plan's one real worker step
 * (`WORKDAY_LOGIN`) reports back, persisted verbatim in the automation
 * plan's `result` column (see `outcome.js`'s WORKDAY branch). This is
 * deliberately NOT a form-fill or submission outcome — Workday's real,
 * multi-step application form was never observed or implemented in this
 * phase; the only thing this plan type ever proves is whether the
 * candidate's saved credential signs in on the employer's real Workday
 * sign-in page, so the candidate knows before manually finishing the
 * application themselves. `CREDENTIAL_REQUIRED` means no saved credential
 * existed at all, so sign-in was never attempted.
 *
 * <p>Phase 11: `accountCreationAttempted` marks the other plan shape this
 * same outcome type now also carries — a candidate-authorized attempt to
 * create a NEW Workday account (`POST /apply/applications/{id}/workday-account`),
 * never a login check. `ACCOUNT_CREATED`/`ACCOUNT_CREATE_FAILED`/
 * `TERMS_NOT_AUTHORIZED` only ever appear on that plan shape; a single plan
 * is always one or the other, never both.
 */
export interface WorkdayOutcome {
  type: 'WORKDAY_OUTCOME';
  planType: 'WORKDAY';
  credentialSaved: boolean;
  accountCreationAttempted?: boolean;
  loginStatus: 'CREDENTIAL_REQUIRED' | 'LOGIN_SUCCEEDED' | 'LOGIN_FAILED' | 'FORM_NOT_FOUND'
    | 'ACCOUNT_CREATED' | 'ACCOUNT_CREATE_FAILED' | 'TERMS_NOT_AUTHORIZED';
  reason?: string | null;
  applicationUrl?: string | null;
}

/**
 * Phase 11A: GET /apply/applications/{id}/workday-account/verification-status
 * — a read-only poll. Never carries an OTP or a link, by construction: the
 * backend composes this from the account-creation plan's own result plus a
 * non-consuming mailbox probe, and this type has no field for either secret.
 * `provider`/`receivedAt` are only ever set when `status` is
 * `VERIFICATION_MESSAGE_MATCHED`.
 */
export interface WorkdayAccountVerificationStatus {
  status: 'ACCOUNT_CREATION_REQUIRED' | 'ACCOUNT_CREATION_IN_PROGRESS' | 'TERMS_NOT_AUTHORIZED'
    | 'ACCOUNT_CREATE_FAILED' | 'FORM_NOT_FOUND' | 'VERIFICATION_MESSAGE_PENDING'
    | 'VERIFICATION_MESSAGE_MATCHED' | 'HUMAN_ASSISTANCE_REQUIRED' | 'VERIFICATION_FAILED_OR_EXPIRED';
  provider?: string | null;
  receivedAt?: string | null;
  detail?: string | null;
}

/**
 * Phase 14: the structured outcome an ASHBY plan's ASHBY_APPLY step reports
 * back, persisted verbatim in the automation plan's `result` column (see
 * `outcome.js`'s ASHBY branch) — mirrors {@link ZohoRecruitOutcome}'s shape
 * exactly (no cover letter: Ashby's one live-sampled posting has no matching
 * field — see `AshbyExecutionPlanService`'s own module comment). Unlike
 * Zoho/Lever, an ASHBY plan CAN reach SUBMITTED — but only once a separate,
 * explicit `ASHBY_SUBMIT_CLICK` step (queued via the plan's existing
 * approve-submit / prepare-submit actions, never from this outcome alone)
 * has run and the worker's own evidence-based confirmation says so.
 */
export interface AshbyOutcome {
  type: 'ASHBY_OUTCOME';
  planType: 'ASHBY';
  filled: ZohoRecruitField[];
  requiredGaps: ZohoRecruitField[];
  fields?: ZohoRecruitField[];
  resumeUploadState: ZohoDocumentUploadState;
  resumeUploadReason?: string | null;
  formFound?: boolean;
  applicationUrl?: string | null;
}

export interface WorkdayField {
  id?: string;
  label: string;
  category: string;
  value?: string | null;
  required?: boolean;
  reason?: string | null;
}

export type WorkdayDocumentUploadState =
  | 'NO_FIELD'
  | 'NO_ARTIFACT'
  | 'REJECTED'
  | 'ATTACHED'
  | 'CONFIRMED';

/**
 * Phase 19: the structured outcome a WORKDAY plan's WORKDAY_APPLY step reports
 * back, persisted verbatim in the automation plan's `result` column (see
 * `outcome.js`'s WORKDAY branch).
 */
export interface WorkdayApplicationOutcome {
  type: 'WORKDAY_APPLICATION_OUTCOME';
  planType: 'WORKDAY';
  step?: string | null;
  filledCategories?: string[];
  requiredGaps?: WorkdayField[];
  cvUploadState?: WorkdayDocumentUploadState | string | null;
  coverLetterUploadState?: WorkdayDocumentUploadState | string | null;
  applicationUrl?: string | null;
  // Legacy fallback fields in case an older stored plan row used them
  currentStep?: string | null;
  filled?: WorkdayField[];
  fields?: WorkdayField[];
  resumeUploadState?: string | null;
  resumeUploadReason?: string | null;
  coverLetterUploadReason?: string | null;
  formFound?: boolean;
  credentialSaved?: boolean;
}

/**
 * Phase 15 & 19: the structured outcome an automation plan reports back when a
 * real submit click could not be confirmed, persisted verbatim in the
 * automation plan's `result` column.
 */
export interface ValidationErrorDetail {
  message: string;
  label?: string | null;
  questionKey?: string | null;
  controlId?: string | null;
  frameIndex?: number | null;
  scope?: string;
  source?: string;
}

export interface SubmissionReconciliationResult {
  type: 'SUBMISSION_RECONCILIATION';
  planType: 'GREENHOUSE' | 'ASHBY' | 'WORKDAY' | 'UNIVERSAL';
  category: string;
  evidence: string;
  validationErrors?: string[];
  validationErrorDetails?: ValidationErrorDetail[];
}

export interface UniversalOutcome {
  type: 'UNIVERSAL_OUTCOME';
  planType: 'UNIVERSAL';
  filled: string[];
  requiredGaps: Array<{ questionKey?: string; questionText?: string; reason?: string }>;
  skippedOptional?: string[];
  unsupported?: Array<{ key?: string; label?: string; reason?: string }>;
  resumeUploadState?: string;
  coverLetterUploadState?: string;
  currentUrl?: string;
  pageIndex?: number;
  completedPages?: number[];
  blockedResources?: Array<{ url: string; resourceType: string; reason: string }>;
  closedShadowHosts?: string[];
  validationErrors?: string[];
  validationErrorDetails?: ValidationErrorDetail[];
  loginSucceeded?: boolean;
}

export interface EmployerCredentialSummary {
  id?: string;
  employerDomain: string;
  username: string;
  status: string;
  updatedAt?: string | null;
}

/** GET /automation/plans/{id} — the fields the Zoho Recruit / Lever / Workday / Ashby / Universal review panels read. */
export interface AutomationPlanView {
  id: string;
  applicationId: string;
  targetUrl: string;
  status: string;
  plan?: { planType?: string | null } | null;
  result?: (ZohoRecruitOutcome | LeverOutcome | WorkdayOutcome | WorkdayApplicationOutcome | AshbyOutcome | UniversalOutcome | PlanErrorResult | SubmissionReconciliationResult)[] | null;
  submitApproved: boolean;
  heartbeatAt?: string | null;
  updatedAt: string;
}

export interface ApplicationTimelineEvent {
  id: string;
  type: string;
  payload: Record<string, unknown>;
  actor: string;
  occurred_at: string;
}

export interface WorkExperience {
  id: string;
  company: string;
  title: string;
  start_month?: string;
  startMonth?: string;
  end_month?: string | null;
  endMonth?: string | null;
  location?: string;
  bullets: Array<{ id?: string; text: string }>;
  sort_order?: number;
  sortOrder?: number;
  startDatePrecision?: 'YEAR' | 'MONTH' | null;
  endDatePrecision?: 'YEAR' | 'MONTH' | null;
  start_date_precision?: 'YEAR' | 'MONTH' | null;
  end_date_precision?: 'YEAR' | 'MONTH' | null;
}

export interface Skill {
  id: string;
  name: string;
  category?: string;
  mastery: number; // 1-5
  years?: number;
}

export interface Education {
  id: string;
  institution: string;
  qualification: string;
  field?: string;
  start_year?: number;
  end_year?: number;
  grade?: string;
}

export interface Project {
  id: string;
  name: string;
  summary?: string;
  url?: string;
  bullets: Array<{ id?: string; text: string }>;
}

export interface Certification {
  id: string;
  name: string;
  issuer?: string;
  issued_on?: string;
  issuedOn?: string;
  credential_id?: string;
  credentialId?: string;
  issuedOnPrecision?: 'YEAR' | 'MONTH' | null;
  issued_on_precision?: 'YEAR' | 'MONTH' | null;
}

export interface Profile {
  id: string;
  user_id: string;
  headline?: string;
  phone?: string;
  location?: string;
  work_eligibility: WorkEligibility;
  career_goals: { summary?: string; [key: string]: unknown };
  professional_summary?: string;
  links?: Record<string, unknown>;
  master_revision: number;
  setup_status: 'INCOMPLETE' | 'READY';
  experiences: WorkExperience[];
  skills: Skill[];
  education: Education[];
  projects: Project[];
  certifications: Certification[];
}

export interface ScoringWeights {
  skill: number;
  experience: number;
  visa: number;
  location: number;
  salary: number;
  career: number;
  difficulty: number;
}

// Matches the API's actual JSON casing (Jackson default camelCase, confirmed
// against the live endpoint). The previous snake_case shape never matched the
// wire format, so most saved values silently fell back to UI defaults on load.
export interface PreferenceSet {
  id: string;
  profileId: string;
  titles: string[];
  keywordsInclude: string[];
  keywordsExclude: string[];
  requiredSkills: string[];
  locationsAllowed: string[];
  remoteTypes: string[];
  employmentTypes: string[];
  experienceLevels?: string[];
  companySizePref?: string[];
  industryPref?: string[];
  /** Absent or null = no salary floor. Never defaulted by the UI. */
  salaryMinGbp?: number | null;
  sponsorshipPolicy: 'SPONSORSHIP_REQUIRED' | 'SPONSORSHIP_PREFERRED' | 'SPONSORSHIP_NOT_REQUIRED' | 'SHOW_ALL';
  applicationMode: ApplicationMode;
  scoringWeights: ScoringWeights;
  /**
   * Free-form extension bag (PUT full-replacement semantics — see
   * PreferenceSetRecord's own backend doc comment). Phase 9 uses exactly one
   * key here, `countries` (ISO-3166-1 alpha-2 codes), to drive WHICH
   * region-scoped discovery sources `POST /discovery/run-for-me` selects —
   * never used for post-discovery job filtering (that stays `locationsAllowed`).
   */
  extraFilters?: { countries?: string[] } & Record<string, unknown>;
  isActive: boolean;
}

/**
 * GET /api/v1/ats-capabilities — Phase 10's honest, backend-verified ATS
 * capability model (see AtsCapabilityRegistry's own doc comment). Static
 * product facts, not per-candidate data. The frontend uses `hostPatterns` to
 * classify a job's own `application_url` and `summary` to pick a truthful,
 * non-technical label — never inventing its own classification scheme.
 */
export interface AtsCapabilityRow {
  kind: string;
  displayName: string;
  hostPatterns: string[];
  summary: 'DISCOVERY_ONLY' | 'MANUAL_APPLICATION_REQUIRED' | 'PREPARATION_AVAILABLE'
    | 'SIGN_IN_READINESS_ONLY' | 'FORM_FILL_AVAILABLE' | 'SUBMISSION_AVAILABLE' | 'SUBMISSION_VERIFIED';
  dimensions: Record<string, string>;
  verificationNote: string;
}

/** POST /api/v1/discovery/run-for-me — Phase 9's preference-driven, multi-source discovery run. */
export interface DiscoveryRunSummary {
  quotaExceeded: boolean;
  sourcesQueried: number;
  sourcesSucceeded: number;
  sourcesFailed: number;
  sourcesRequireConfiguration: number;
  newJobs: number;
  updatedJobs: number;
  totalListed: number;
  notes: string[];
}

// The decision engine's application modes (mirrors ApplicationDecisionService).
export type ApplicationMode = 'MANUAL' | 'ASSISTED' | 'CONTROLLED_AUTO';

/**
 * How well the backend could resolve the owner's auto-approval rule (Phase 7.3).
 *
 *  - CONFIGURED: a valid saved rule was loaded.
 *  - ABSENT: no custom rule exists, so the decision mode's defaults apply.
 *  - UNREADABLE: the rule could not be retrieved or validated. The backend
 *    fails closed: automatic approval is paused and matches wait for review.
 *    This is returned as HTTP 503, never as a successful response, so a
 *    database or validation error can never be mistaken for "no rule".
 */
export type ApprovalRuleAvailability = 'CONFIGURED' | 'ABSENT' | 'UNREADABLE';

// Per-user auto-approval rule from GET/PUT /api/v1/approval-rules (Phase 7).
// The rule can toggle automatic approval and set a minimum score threshold;
// it can never bypass hard stops, quotas, or safety gates. Only returned for
// the CONFIGURED and ABSENT states; an unreadable rule returns 503 instead.
export interface ApprovalRule {
  availability: ApprovalRuleAvailability;
  configured: boolean;
  autoApproveEnabled: boolean;
  minScore: number;
  applicationMode: ApplicationMode;
  /** ASSISTED-mode score floor the backend applies when no rule is saved. */
  assistedFloor: number;
}

// GET /api/v1/approval-rules/activity (Robin x Tsenta continuation): the
// decision engine's own persisted decisions, aggregated — never a separate
// tracking mechanism, so it can never disagree with what actually happened.
export interface ApprovalActivityWindow {
  considered: number;
  byDecision: Record<string, number>;
}

export interface ApprovalActivity {
  today: ApprovalActivityWindow;
  last7Days: ApprovalActivityWindow;
  dailyApplicationQuota: { used: number; limit: number; remaining: number };
}

// GET/PUT /api/v1/auto-apply/settings (Phase 5, Robin x Tsenta continuation):
// the explicit, bounded Auto Apply BATCH feature's own candidate-scoped
// configuration. Separate from ApprovalRule/applicationMode above, which
// govern the continuous background decision engine — enabling this setting
// never starts anything by itself; a run is always an explicit POST.
export interface AutoApplySettings {
  enabled: boolean;
  configured: boolean;
  minScore: number;
  dailyCap: number;
  maxBatchSize: number;
  remoteType: string | null;
  location: string | null;
  employmentType: string | null;
  salaryMin: number | null;
}

export type AutoApplyPredictedOutcome =
  | 'WOULD_PREPARE'
  | 'SKIPPED_THRESHOLD'
  | 'SKIPPED_DUPLICATE'
  | 'QUOTA_LIMITED';

export interface AutoApplyPreviewItem {
  jobId: string;
  jobTitle: string;
  companyName: string;
  matchScore: number | null;
  predictedOutcome: AutoApplyPredictedOutcome;
  detail: string | null;
}

// GET /api/v1/auto-apply/preview: a read-only prediction. Nothing is created
// and no quota is consumed by reading this.
export interface AutoApplyPreview {
  jobsConsidered: number;
  jobsEligible: number;
  items: AutoApplyPreviewItem[];
}

export type AutoApplyRunOutcome =
  | 'PREPARED'
  | 'SKIPPED_DUPLICATE'
  | 'SKIPPED_THRESHOLD'
  | 'SKIPPED_MISSING_PROFILE'
  | 'SKIPPED_UNSUPPORTED_FLOW'
  | 'QUOTA_LIMITED'
  | 'FAILED';

// One row of GET/POST /api/v1/auto-apply/runs — a bounded, auditable batch
// run. "prepared" means an application was created and handed to the
// existing asynchronous CV/cover-letter/answer preparation pipeline; it is
// never evidence of submission.
export interface AutoApplyRunSummary {
  id: string;
  status: 'RUNNING' | 'COMPLETED' | 'FAILED';
  jobsConsidered: number;
  jobsEligible: number;
  prepared: number;
  skippedDuplicate: number;
  skippedThreshold: number;
  skippedMissingProfile: number;
  skippedUnsupportedFlow: number;
  quotaLimited: number;
  failures: number;
  startedAt: string;
  completedAt: string | null;
  error: string | null;
}

export interface AutoApplyRunItem {
  jobId: string;
  jobTitle: string;
  companyName: string;
  applicationId: string | null;
  matchScore: number | null;
  outcome: AutoApplyRunOutcome;
  detail: string | null;
  createdAt: string;
}

export interface AutoApplyRunDetail extends AutoApplyRunSummary {
  items: AutoApplyRunItem[];
}

// Owner-scoped application row from GET /api/v1/applications (camelCase wire
// format). Match fields come from the candidate's own job_matches decision.
export interface ApplicationSummary {
  id: string;
  jobId: string;
  status: string;
  mode: string;
  createdAt: string;
  updatedAt: string;
  jobTitle: string;
  company: string;
  jobLocation?: string | null;
  matchScore?: number | null;
  matchRecommendation?: string | null;
  planId?: string | null;
  planStatus?: string | null;
  /**
   * The automation plan's ATS adapter ("GREENHOUSE", "ZOHO_RECRUIT", "INSPECTION",
   * or null when none exists yet). Determines which review UI applies — a
   * ZOHO_RECRUIT plan never offers "Approve for submission" (it has no real
   * submission capability at all), unlike a GREENHOUSE plan in the same
   * AWAITING_APPROVAL status.
   */
  planType?: string | null;
  planSubmitApproved?: boolean | null;
  planHeartbeatAt?: string | null;
  planUpdatedAt?: string | null;
  /**
   * TRACK (Phase 8.3): the status Robin derives from evidence. `status` above
   * stays Robin's internal workflow status; this is what the candidate sees.
   */
  track?: TrackSummary | null;
}

export interface LlmModel {
  id: string;
  provider_id: string;
  model_key: string;
  display_name?: string;
  context_window?: number;
  enabled: boolean;
  notes?: Record<string, unknown>;
}

export interface RoutingPolicy {
  task_type: string;
  primary_model_id?: string;
  fallback_model_ids: string[];
  basis: 'BENCHMARK' | 'MANUAL' | 'DEFAULT';
  based_on_run_id?: string;
  rationale?: string;
  updated_at: string;
}

export interface BenchmarkRun {
  id: string;
  suite: string;
  task_type: string;
  status: 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
  started_at: string;
  finished_at?: string;
  notes?: string;
}

export interface BenchmarkResult {
  id: string;
  model_id: string;
  case_index: number;
  passed: boolean;
  score: number;
  metrics: {
    latency_ms: number;
    json_valid: boolean;
    retries: number;
  };
}

export interface JobSource {
  id: string;
  kind: string;
  org_identifier: string;
  display_name: string;
  policy: string;
  schedule_cron?: string | null;
  rate_limit_per_min: number;
  enabled: boolean;
  failure_streak: number;
  last_run_at?: string;
  last_attempted_at?: string | null;
  last_success_at?: string | null;
  /** JSON text of the last run's counters (listed/created/updated/…, duration, failure category). */
  last_run?: string | Record<string, unknown> | null;
  /** JSON text of the recorded health ({status, checked_at, detail, error, failure_streak, circuit}). */
  health?: string | Record<string, unknown> | null;
}

/** GET /sources/coverage — one row per platform (operations view only). */
export interface PlatformCoverage {
  kind: string;
  name: string;
  group: 'A' | 'B' | 'C' | 'AGGREGATOR';
  aliases: string[];
  readiness: 'LIVE_VALIDATED' | 'FIXTURE_VALIDATED' | 'UNVERIFIED' | 'BLOCKED';
  adapter: boolean;
  status: 'SUPPORTED' | 'NEEDS_BOARD_CONFIGURATION' | 'TEMPORARILY_UNAVAILABLE' | 'BLOCKED' | 'UNVERIFIED';
  configuration: string;
  /** Installation settings the platform needs (such as API keys) are present. */
  settings_configured: boolean;
  configured_sources: number;
  enabled_sources: number;
  /** Enabled sources that have run at least once. */
  attempted_sources: number;
  /** Enabled sources that have succeeded and are not failing now. */
  successful_sources: number;
  failing_sources: number;
  last_success_at: string | null;
}

/** POST /jobs/import-url result. */
export interface BoardImportResult {
  status: 'RESOLVED' | 'NEEDS_CONFIGURATION' | 'UNSUPPORTED' | 'UNRECOGNIZED' | 'CONFIGURED' | 'SOURCE_DISABLED' | 'RESOLUTION_PENDING';
  url?: string;
  message?: string;
  platform?: { kind: string; name: string; readiness: string; board_format: string };
  platforms?: Array<{ kind: string; name: string; readiness: string; board_format: string }>;
  board?: string;
  existing_source?: { id: string; enabled: boolean; display_name: string };
  preview?: { listed_on_first_page: number; more_pages_possible: boolean; sample_titles: string[]; employer?: string; problem?: string };
  source_id?: string;
  run?: { status: string; complete: boolean; counts: Record<string, number | boolean>; failure?: string };
}

export interface AuditLog {
  id: string;
  actor: string;
  action: string;
  entity_type?: string;
  entity_id?: string;
  before_state?: unknown;
  after_state?: unknown;
  ip?: string;
  correlation_id?: string;
  created_at: string;
}

export interface ResumeAtsAnalysis {
  id: string;
  profileId: string;
  jobId: string;
  applicationId?: string;
  inputHash: string;
  role: string;
  domain: string;
  requiredSkills: string[];
  preferredSkills: string[];
  normalizedSkills: Record<string, string>;
  verifiedEvidence: Array<{ source_type: string; evidence_id: string; claim: string; evidence_status: string }>;
  gaps: string[];
  atsReport: Record<string, unknown>;
  cvVersionId: string;
  resumeMarkdown: string;
  profileRevision: number;
  profileSnapshotHash: string;
  contentSha256: string;
}

// Matches the API's actual JSON casing (camelCase) — the previous snake_case
// declarations never matched the wire format, which left letter/answer bodies
// rendering as blank cards.
export interface CoverLetter {
  id: string;
  profileId: string;
  jobId: string;
  applicationId?: string;
  version: number;
  title: string;
  bodyMarkdown: string;
  claimsValidation: {
    passed: boolean;
    issues?: string[];
    findings?: ValidationFinding[];
    validator_version?: string;
    blocker_count?: number;
    warning_count?: number;
    scope?: string;
  };
  isApproved: boolean;
  createdAt: string;
  updatedAt: string;
  contentSha256?: string | null;
  parentVersionId?: string | null;
  origin?: 'GENERATED' | 'USER_CORRECTED';
  pdfStored?: boolean;
}

/** One finding from the backend DocumentFactValidator. */
export interface ValidationFinding {
  code: string;
  severity: 'BLOCKER' | 'WARNING';
  kind: 'DETERMINISTIC' | 'HEURISTIC';
  claim: string;
  message: string;
}

export interface DocumentValidation {
  validator_version: string;
  passed: boolean;
  blocker_count: number;
  warning_count: number;
  findings: ValidationFinding[];
  scope?: string;
}

/** GET /resume-intelligence/job/{jobId} */
export interface LatestCvResponse {
  cv: null | {
    analysis: ResumeAtsAnalysis;
    artifact: { present: boolean; intact: boolean; sha256: string | null; byteSize: number };
    review: null | { approved: boolean; decidedBy: string; decidedAt: string; contentSha256: string };
  };
}

export interface ComparisonItem { id: string; label: string }
export interface ComparisonEntry extends ComparisonItem {
  status: 'RETAINED' | 'SHORTENED' | 'OMITTED';
  sourceBullets: number;
  renderedBullets: number;
}

/** GET /resume-intelligence/cv/{id}/comparison */
export interface CvComparison {
  cvVersionId: string;
  generatedFromProfileRevision: number;
  currentProfileRevision: number;
  sourceMatchesGeneration: boolean;
  sourceNote: string;
  method: string;
  skills: { emphasisedForJob: ComparisonItem[]; retained: ComparisonItem[]; omitted: ComparisonItem[] };
  requirements: {
    evidenced: Array<{ requirement: string; sourceType: string; sourceId: string; sourceLabel: string }>;
    missingFromProfile: string[];
    preferred: string[];
    note: string;
  };
  sections: Array<{ section: string; items: ComparisonEntry[] }>;
  inCvButNotInCurrentProfile: string[];
  attention: Array<{ severity: string; kind: string; message: string }>;
  sourceRecords: {
    summaryPresent: boolean;
    skills: ComparisonItem[];
    experiences: ComparisonItem[];
    projects: ComparisonItem[];
    education: ComparisonItem[];
    certifications: ComparisonItem[];
  };
}

export interface PrepItem { area: string; code: string; message: string }

/** GET /prep/jobs/{jobId}/readiness */
export interface PrepReadiness {
  jobId: string;
  applicationId: string | null;
  applicationStatus: string | null;
  overall: 'NOT_STARTED' | 'BLOCKED' | 'IN_PROGRESS' | 'READY_FOR_REVIEW';
  overallLabel: string;
  cv: { state: string; cvVersionId?: string; linkedToApplication?: boolean | null; artifactIntact?: boolean; approved?: boolean };
  coverLetter: { state: string; requirement: string; versions: number; coverLetterId?: string; version?: number; approved?: boolean };
  answers: { total: number; confirmed: number; unconfirmed: number; needsInput: number; requiredQuestionsKnown: boolean };
  blockers: PrepItem[];
  actions: PrepItem[];
  notChecked: string[];
  note: string;
  computedAt: string;
}
export interface ApplicationAnswer {
  id: string;
  profileId: string;
  jobId: string;
  applicationId?: string;
  questionText: string;
  questionType: string;
  answerText: string;
  confidence: number;
  status: 'ANSWERED' | 'NEEDS_USER_INPUT' | 'HARD_STOP';
  humanConfirmed: boolean;
  validationNotes?: {
    questionType?: string;
    issues?: string[];
  };
  createdAt: string;
  updatedAt: string;
}

/** One actionable blocker/warning from the server-side APPLY readiness gate. */
export interface ApplyReadinessItem {
  area: string;
  code: string;
  message: string;
}

/**
 * One employer form question as captured from the real application form.
 * requiredState is evidence-backed tri-state: UNKNOWN never means optional.
 * answerState distinguishes confirmed candidate answers from drafts.
 */
export interface ApplyQuestionItem {
  questionKey: string;
  questionText: string;
  requiredState: 'REQUIRED' | 'OPTIONAL' | 'UNKNOWN';
  answerType: string;
  options: string[];
  answerState: 'CONFIRMED' | 'UNCONFIRMED' | 'MISSING' | 'NEEDS_USER_INPUT' | 'HARD_STOP' | string;
  answerOrigin?: string | null;
  answerId?: string | null;
  answerText?: string | null;
  formUrl: string;
}

/** GET /apply/applications/{id}/readiness — recomputed from records per request. */
export interface ApplyReadiness {
  availability: 'AVAILABLE' | 'UNAVAILABLE';
  application: {
    applicationId: string;
    jobId: string;
    jobTitle: string;
    company: string;
    applicationUrl: string;
    status: string;
  };
  documents: {
    cv: { versionId: string; pdfSha256: string; byteSize: number; reviewedAt: string } | null;
    coverLetter: {
      versionId: string;
      version: number;
      origin: string;
      bodySha256: string;
      pdfSha256: string;
    } | null;
    coverLetterRequirement: 'REQUIRED' | 'OPTIONAL' | 'UNKNOWN';
    selectionBlocked: boolean;
  };
  questions: {
    formCaptured: boolean;
    formUrl: string | null;
    items: ApplyQuestionItem[];
    storedAnswerCount: number;
    confirmedCount: number;
  };
  duplicates: {
    checked: boolean;
    status: 'NONE' | 'DUPLICATE';
    items: Array<{ applicationId: string; jobId: string; matchReason: string }>;
  };
  decision: { applicationMode: string; ruleAvailability: string };
  blockers: ApplyReadinessItem[];
  warnings: ApplyReadinessItem[];
  unknowns: string[];
  packageReady: boolean;
  packagePreview: {
    documents: { cv: string | null; coverLetter: string | null };
    coverLetterRequirement: string;
    note: string;
  };
  note: string;
  computedAt: string;
}


/* ------------------------------------------------------------------ */
/* TRACK (Phase 8.3)                                                   */
/* ------------------------------------------------------------------ */

/** Reconciled, candidate-facing application stage (derived at read time, never stored). */
export type TrackStage =
  | 'PREPARING'
  | 'READY_TO_APPLY'
  | 'APPLYING'
  | 'APPLIED'
  | 'ACKNOWLEDGED'
  | 'IN_CONTACT'
  | 'ASSESSMENT'
  | 'INTERVIEW'
  | 'OFFER'
  | 'REJECTED'
  | 'WITHDRAWN'
  | 'STOPPED'
  | 'NEEDS_REVIEW'
  | 'UNKNOWN';

/** What the current stage rests on, strongest first. */
export type TrackBasis = 'VERIFIED' | 'CANDIDATE_CONFIRMED' | 'CANDIDATE_REPORTED' | 'UNVERIFIED' | 'INTERNAL' | 'INFERRED';
export type TrackSubmissionState = 'CONFIRMED' | 'UNVERIFIED' | 'UNKNOWN' | 'CONFLICTING';
export type TrackAcknowledgementState = 'VERIFIED' | 'UNVERIFIED' | 'NONE';
/** The strongest source behind the submission state (Stage 3I Phase 2). Browser observation is never employer verification. */
export type TrackSubmissionLevel =
  | 'NOT_ATTEMPTED'
  | 'ATTEMPT_RECORDED'
  | 'BROWSER_OBSERVED'
  | 'CANDIDATE_REPORTED'
  | 'EMPLOYER_EMAIL_UNVERIFIED'
  | 'SANDBOX_VERIFIED'
  | 'EMPLOYER_EMAIL_VERIFIED'
  | 'CONFLICTING';
export type TrackEventClassification = 'INTERNAL' | 'EXTERNAL' | 'INFERRED' | 'CANDIDATE_REPORTED';
export type TrackVerification = 'NOT_APPLICABLE' | 'VERIFIED' | 'UNVERIFIED' | 'REJECTED' | 'UNKNOWN';
export type TrackTimePrecision = 'EXACT' | 'DATE' | 'UNKNOWN';
export type TrackReportKind =
  | 'SUBMITTED'
  | 'ACKNOWLEDGED'
  | 'RECRUITER_CONTACT'
  | 'ASSESSMENT'
  | 'INTERVIEW'
  | 'OFFER'
  | 'REJECTED'
  | 'WITHDRAWN';

/** Compact TRACK state carried by each row of GET /applications. */
export interface TrackSummary {
  availability: 'AVAILABLE' | 'UNAVAILABLE';
  status?: TrackStage;
  label?: string;
  basis?: TrackBasis | null;
  submission?: TrackSubmissionState;
  submissionLevel?: TrackSubmissionLevel | null;
  sandbox?: boolean;
  needsReview?: boolean;
  attentionCount?: number;
  pending?: string | null;
}

export interface TrackApplicationRef {
  applicationId: string;
  jobTitle: string;
  company: string;
  location?: string | null;
  createdAt?: string | null;
}

export interface TrackAttention {
  code: string;
  message: string;
  emailId?: string | null;
  receiptId?: string | null;
}

export interface TrackConflict {
  code: string;
  message: string;
  /** Both original values with their provenance, e.g. "acknowledgement:APP-1", "browser-observed:APP-2". */
  references?: string[];
}

/** The current durable correlation decision for a receipt (V071 application_receipt_links). */
export interface TrackReceiptLink {
  decision: 'LINKED' | 'CANDIDATE_CONFIRMED' | 'CANDIDATE_REJECTED' | 'NOT_ASSESSED';
  origin: 'INGESTION' | 'CANDIDATE_REVIEW' | 'V071_BACKFILL';
  referenceConsistency: 'ALIGNED' | 'CONFLICTING' | 'NOT_COMPARABLE' | 'NOT_ASSESSED';
  referenceDetail: string | null;
  submissionReference: string | null;
  temporalStatus:
    | 'PLAUSIBLE'
    | 'BEFORE_SUBMISSION'
    | 'FUTURE_DATED'
    | 'EVIDENCE_TIME_UNKNOWN'
    | 'NO_SUBMISSION_ANCHOR'
    | 'NOT_ASSESSED';
  anchorSource: 'PRE_SUBMIT_ATTEMPT' | 'SUBMIT_APPROVAL' | 'CANDIDATE_REPORTED_SUBMISSION' | 'NONE';
  anchorAt: string | null;
  linkedAt: string | null;
  policyVersion: string;
}

/** Robin's own submission record: where it came from and when — never employer verification. */
export interface TrackSubmissionEvidence {
  recorded: boolean;
  anchor: { source: string; at: string; precision: TrackTimePrecision; clockSkewSeconds: number } | null;
  source?: string;
  recordedAt?: string | null;
  recordedAtSource?: string;
  atsPlatform?: string;
  browserObserved?: boolean;
  sandboxVerified?: boolean;
  employerVerified?: false;
  schema?: string;
  observation?: string | null;
  confirmationReference?: string | null;
  documentsWithoutUploadProof?: string[];
}

/** One piece of submission evidence and the verification policy's outcome for it. */
export interface TrackReceipt {
  id: string;
  evidenceType: 'EMPLOYER_ACKNOWLEDGEMENT_EMAIL' | 'CANDIDATE_STATEMENT';
  evidenceLabel: string;
  channel: 'MAILBOX_CONNECTOR' | 'CANDIDATE_FORWARDED' | 'CANDIDATE_ENTERED';
  channelLabel: string;
  verification: TrackVerification;
  verificationLabel: string;
  /** Why the verification policy reached its outcome, one entry per rule checked. */
  reasons: Array<{ code: string; message: string }>;
  policyVersion: string;
  summary: string | null;
  externalReference: string | null;
  evidenceAt: string | null;
  evidenceAtPrecision: TrackTimePrecision;
  capturedAt: string | null;
  candidateReview: 'CONFIRMED' | 'REJECTED' | null;
  candidateReviewedAt: string | null;
  reviewVersion: number;
  emailId: string | null;
  /** Where the evidence time came from: the mail provider, or a value you entered. */
  evidenceAtSource?: 'PROVIDER_RECEIPT' | 'CANDIDATE_SUPPLIED' | 'NONE';
  link?: TrackReceiptLink | null;
}

/** An employer message waiting for the candidate's decision. */
export interface TrackReviewItem {
  emailId: string;
  status: string;
  reviewType: 'CONFLICT' | 'ASSOCIATION' | 'UNMATCHED' | 'MEANING';
  subject: string | null;
  from: string | null;
  receivedAt: string | null;
  receivedTimeKnown: boolean;
  category: string;
  categoryLabel: string;
  categoryConfirmed: boolean;
  confidence: number | null;
  confidenceNote: string;
  excerpt: string | null;
  rationale: Array<{ code: string; message: string }> | null;
  decisionVersion: number;
  addedBy: 'YOU' | 'MAILBOX_CONNECTOR';
  currentApplication: TrackApplicationRef | null;
  candidates: Array<TrackApplicationRef & { signals: string[] }>;
  allowedCategories: Array<{ value: string; label: string }>;
}

/** GET /applications/{id}/track */
export interface ApplicationTrack {
  applicationId: string;
  availability: 'AVAILABLE';
  application: TrackApplicationRef;
  status: TrackStage;
  label: string;
  basis: TrackBasis | null;
  basisLabel: string | null;
  reason: string;
  since: string | null;
  sincePrecision: TrackTimePrecision | null;
  evidenceStage: TrackStage;
  recordedStatus: string;
  recordedStatusLabel: string;
  submission: {
    state: TrackSubmissionState;
    label: string;
    reason: string;
    verificationLevel?: TrackSubmissionLevel | null;
    sandbox?: boolean;
  };
  acknowledgement: { state: TrackAcknowledgementState; label: string };
  communications: { linkedMessages: number; awaitingReview: number };
  pending: { stage: TrackStage; label: string; emailId: string | null } | null;
  attention: TrackAttention[];
  unknowns: string[];
  conflicts: TrackConflict[];
  needsReview: boolean;
  robinSubmission: { submitted: boolean; note: string };
  receipts: TrackReceipt[];
  submissionEvidence?: TrackSubmissionEvidence;
  reviews: TrackReviewItem[];
  mailbox: { connected: boolean; note: string };
  versions?: Record<string, string>;
  threads?: Array<{
    threadId: string;
    subject: string;
    messageCount: number;
    lastMessageAt: string | null;
    latestClassification: string;
  }>;
  followUp?: {
    due: boolean;
    dueDate: string | null;
    status: 'NONE' | 'PENDING' | 'DUE' | 'NOT_NEEDED';
  };
  computedAt: string;
  replayed?: boolean;
}

/** One neutral timeline entry (no discovery-source or platform names by construction). */
export interface TrackTimelineItem {
  id: string;
  type: string;
  summary: string;
  classification: TrackEventClassification;
  verification: TrackVerification;
  label: string;
  actor: 'ROBIN' | 'YOU' | 'EMPLOYER';
  occurredAt: string | null;
  occurredOn: string | null;
  occurredAtPrecision: TrackTimePrecision;
  recordedAt: string | null;
  supersedes: string | null;
  receiptId: string | null;
  emailId: string | null;
}

/** GET /applications/{id}/track/timeline — `nextCursor` is "" when there is no further page. */
export interface TrackTimelinePage {
  items: TrackTimelineItem[];
  nextCursor: string;
  limit: number;
}

/** GET /track/reviews */
export interface TrackReviewQueueResponse {
  items: TrackReviewItem[];
  mailboxConnected: boolean;
}

/** POST /emails/ingest */
export interface EmailIngestResult {
  emailId: string | null;
  classification: string | null;
  applicationId: string | null;
  replayed: boolean;
  associationStatus: string | null;
  needsReview: boolean;
  receiptVerification: string | null;
}

/** Application Submission Receipt — matches ApplicationReceiptService.SubmissionReceipt */
export interface IdentityReceipt {
  name: string | null;
  firstName: string | null;
  lastName: string | null;
  email: string | null;
  phone: string | null;
  addressLine1: string | null;
  linkedIn: string | null;
  /**
   * Where the values come from (Stage 3I Phase 6): the submit step's identity or fields, the Universal
   * package's verified profile facts the browser filled from, or the current profile (no attempt yet).
   * Never the employer's copy. Known values: SUBMIT_STEP_IDENTITY, SUBMIT_STEP_FIELDS,
   * PREPARED_PACKAGE_PROFILE_FACTS, CURRENT_PROFILE (kept a string, like the other server
   * vocabularies here, so an unknown future value renders without a provenance note).
   */
  source?: string | null;
}

export interface DocumentReceipt {
  versionId: string | null;
  title: string | null;
  kind: string | null;
  sha256: string | null;
  byteSize: number | null;
  purpose: string | null;
  fileName: string | null;
  validationPassed: boolean | null;
}

export interface AnswerReceipt {
  question: string;
  answer: string;
}

export interface ConfirmationEvidence {
  confirmed: boolean;
  confirmationId: string | null;
  observedSignals: string[];
  summary: string | null;
}

export interface ReconciliationDetails {
  required: boolean;
  reason: string | null;
  suggestedAction: string | null;
}

export interface FailureDetails {
  failed: boolean;
  reason: string | null;
  code: string | null;
}

export interface AuthorizationRecord {
  approved: boolean;
  policy: string | null;
  approvedAt: string | null;
  actor: string | null;
}

export interface AttemptSummary {
  attemptId: string;
  attemptNumber: number;
  atsKind: string;
  idempotencyKey: string | null;
  status: string;
  submitted: boolean;
  createdAt: string | null;
  updatedAt: string | null;
  isLatest: boolean;
}

export type VerificationLevel =
  | 'NOT_ATTEMPTED'
  | 'ATTEMPT_RECORDED'
  | 'BROWSER_OBSERVED'
  | 'SANDBOX_VERIFIED'
  | 'FAILED';

export interface SubmissionReceipt {
  receiptId: string | null;
  applicationId: string;
  jobId: string;
  jobTitle: string | null;
  company: string | null;
  applicationUrl: string | null;
  atsKind: string;
  attemptNumber: number;
  isLatest: boolean;
  idempotencyKey: string | null;
  status: string;
  submitted: boolean;
  submittedAt: string | null;
  createdAt: string | null;
  updatedAt: string | null;
  authorization: AuthorizationRecord;
  submittedIdentity: IdentityReceipt;
  submittedAnswers: AnswerReceipt[];
  cv: DocumentReceipt | null;
  coverLetter: DocumentReceipt | null;
  confirmation: ConfirmationEvidence;
  reconciliation: ReconciliationDetails;
  failure: FailureDetails;
  attemptHistory: AttemptSummary[];
  verificationLevel?: VerificationLevel | string;
  /** Stage 3I Phase 2: what the browser evidence of a Universal attempt shows. Never employer verification. */
  browserEvidence?: BrowserEvidenceView | null;
}

export interface DocumentUploadView {
  kind: 'cv' | 'coverLetter' | string;
  uploadVerification: 'FILE_PART_OBSERVED' | 'ATTACHED_NOT_CONFIRMED' | 'NOT_ATTACHED' | 'NO_FIELD' | 'NOT_RECORDED' | string;
  label: string;
  attachedSha256: string | null;
  bytesObserved: boolean;
}

export interface BrowserEvidenceView {
  schemaVersion: string | null;
  schemaKind: string;
  browserObserved: boolean;
  assessment: string;
  assessmentReason: string;
  redirectChain: Array<{ host: string | null; status: number | null }>;
  finalOrigin: string | null;
  documents: DocumentUploadView[];
  observedAt: string | null;
  identifierSource: string | null;
  employerVerification: 'NOT_VERIFIED_BY_BROWSER' | string;
}

export type HandoffBlockReason = 'CAPTCHA' | 'MFA' | 'CLOUDFLARE_TURNSTILE' | 'EMPLOYER_SECURITY_CHECK';
export type HandoffStatus = 'PENDING' | 'COMPLETED' | 'EXPIRED' | 'CANCELLED';

export interface HandoffSession {
  id: string;
  planId: string;
  applicationId: string;
  profileId: string;
  status: HandoffStatus;
  blockReason: HandoffBlockReason;
  targetUrl: string;
  expiresAt: string;
  completedAt?: string | null;
  cancelledAt?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface SandboxRegistration {
  id: string;
  atsPlatform: string;
  postingUrl: string;
  permittedDomain: string;
  approvedBy: string;
  approvedAt: string;
  revokedAt: string | null;
  active: boolean;
}

export interface SandboxRegistrationsResponse {
  configured: boolean;
  allowedDomains: string[];
  allowedPathPrefixes: string[];
  requireHttps: boolean;
  items: SandboxRegistration[];
}

