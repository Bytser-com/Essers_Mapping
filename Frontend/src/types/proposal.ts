export type Mapping = {
  id: string;
  bronveld: string | null;
  doelveld: string;
  zekerheid: number | null;
  opmerking: string | null;
};

/** One problem the AI review found: the target field, what is wrong and how to fix it (bug IT2627T06-339). */
export type AiFinding = {
  field?: string;
  problem: string;
  solution?: string;
};

export type AiReview = {
  decision?: string;
  summary?: string;
  /** Every finding as a sentence (also kept in newer reviews, for older frontends). */
  findings?: string[];
  /** Newer reviews: field, problem and solution per finding (bug IT2627T06-339). */
  issues?: AiFinding[];
  /** How many problems the AI found; can be more than the findings that were kept. */
  finding_count?: number;
  checked_mappings?: number;
};

/** Status of the AI review or of the conversion after approving (story IT2627T06-63). */
export type StepStatus = "NOT_RUN" | "RUNNING" | "SUCCEEDED" | "FAILED";

export type Proposal = {
  klant: string;
  versie: number;
  status: string;
  /** Raw backend status code (e.g. "AI_CHECKING_REVIEW"); use this for logic, `status` is the Dutch label. */
  statusCode?: string | undefined;
  proposalType?: string | null;
  geupload: string;
  uploadDate?: string | null;
  uploadTime?: string | null;
  updatedDate?: string | null;
  updatedTime?: string | null;
  createdBy?: string | null;
  mappings: Mapping[];
  aiReview?: AiReview | null;
  reviewStatus?: StepStatus;
  conversionStatus?: StepStatus;
};
