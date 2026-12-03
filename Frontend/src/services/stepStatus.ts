import type { StepStatus } from "../types/proposal";

// Dutch labels for the status of the AI review and of the conversion (story IT2627T06-63)
export const STEP_STATUS_LABELS: Record<StepStatus, string> = {
  NOT_RUN: "Niet uitgevoerd",
  RUNNING: "Bezig",
  SUCCEEDED: "Geslaagd",
  FAILED: "Mislukt",
};

/** A known step status, or NOT_RUN when the value is missing or unknown. */
export function toStepStatus(raw?: string | null): StepStatus {
  const value = (raw ?? "").trim().toUpperCase();
  return Object.hasOwn(STEP_STATUS_LABELS, value) ? (value as StepStatus) : "NOT_RUN";
}
