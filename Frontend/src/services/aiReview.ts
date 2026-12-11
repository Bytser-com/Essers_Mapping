// Helpers for the AI review of a proposal (bug IT2627T06-339), used by components/AiRejectionNotice.
import type { AiFinding, AiReview } from "../types/proposal";

/** The structured issues of a newer review, else the sentences of an older one. */
export function shownFindings(aiReview: AiReview | null | undefined): Array<string | AiFinding> {
  const issues = aiReview?.issues;
  return issues && issues.length > 0 ? issues : aiReview?.findings ?? [];
}

/** "1 probleem gevonden" / "3 problemen gevonden" */
export function problemCountLabel(count: number): string {
  return count === 1 ? "1 probleem gevonden" : `${count} problemen gevonden`;
}

/** How many problems the AI found: its own count when it has one, else the findings that were stored. */
export function problemCount(aiReview: AiReview | null | undefined): number {
  const shown = shownFindings(aiReview).length;
  const reported = aiReview?.finding_count;
  return typeof reported === "number" && reported > shown ? reported : shown;
}
