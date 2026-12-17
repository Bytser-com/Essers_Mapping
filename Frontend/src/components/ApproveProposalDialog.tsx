import { useState } from "react";
import { useTranslation } from "../i18n";

export const MAX_DESCRIPTION_LENGTH = 200;

type ApproveProposalDialogProps = {
  customer: string;
  version: number;
  // Approve despite the AI rejection (story IT2627T06-318)
  override?: boolean;
  isSubmitting: boolean;
  onCancel: () => void;
  onConfirm: (description: string) => void;
};

/** Text of the confirm button: an override only converts, a normal approval runs the AI review first. */
function confirmLabel(
  override: boolean,
  isSubmitting: boolean,
  t: ReturnType<typeof useTranslation>["t"],
): string {
  if (isSubmitting) {
    return override ? t("approveDialog.submittingOverride") : t("approveDialog.submittingNormal");
  }
  return override ? t("approveDialog.confirmOverride") : t("approveDialog.confirmNormal");
}

export default function ApproveProposalDialog({
  customer,
  version,
  override = false,
  isSubmitting,
  onCancel,
  onConfirm,
}: Readonly<ApproveProposalDialogProps>) {
  const { t } = useTranslation();
  const [description, setDescription] = useState(() =>
    version === 1 ? t("approveDialog.firstVersionDefault", { customer }) : "",
  );

  return (
    <div className="dialog-backdrop-enter fixed inset-0 z-50 flex items-center justify-center bg-anthracite/45">
      <dialog
        open
        aria-labelledby="approve-dialog-title"
        className="dialog-panel-enter static flex flex-col gap-4 w-120 max-w-[calc(100vw-32px)] m-0 p-7 rounded-large bg-surface"
      >
        <h2 id="approve-dialog-title" className={`m-0 font-title text-xl font-bold ${override ? "text-red" : ""}`}>
          {override ? t("approveDialog.overrideTitle") : t("approveDialog.normalTitle")}
        </h2>

        {override ? (
          <div className="flex flex-col gap-1 rounded-small border border-red/40 bg-red-light px-3.5 py-2.5 text-[13px] text-anthracite">
            <span className="font-semibold text-red">{t("approveDialog.overrideWarningTitle")}</span>
            <span>{t("approveDialog.overrideWarningBody")}</span>
          </div>
        ) : (
          <p className="m-0 text-sm text-grey">{t("approveDialog.normalBody")}</p>
        )}

        <div className="flex flex-col gap-1.5">
          <label htmlFor="approve-description-input" className="text-xs font-semibold text-anthracite">
            {t("approveDialog.descriptionLabel")}
          </label>
          <textarea
            id="approve-description-input"
            value={description}
            onChange={(e) => setDescription(e.target.value)}
            maxLength={MAX_DESCRIPTION_LENGTH}
            placeholder={
              override ? t("approveDialog.overridePlaceholder") : t("approveDialog.normalPlaceholder")
            }
            rows={3}
            disabled={isSubmitting}
            autoFocus
            className="px-3.5 py-2.5 border border-line-grey rounded-small bg-surface text-sm text-anthracite outline-none resize-none focus:border-anthracite"
          />
          <div className="flex justify-end text-[11px]">
            <span className="text-grey tabular-nums">
              {description.length}/{MAX_DESCRIPTION_LENGTH}
            </span>
          </div>
        </div>

        <div className="flex justify-end gap-2.5">
          <button type="button" className="btn" onClick={onCancel} disabled={isSubmitting}>
            {t("common.cancel")}
          </button>
          <button
            type="button"
            className={`btn flex items-center gap-2 ${override ? "btn--danger" : "btn--primary"}`}
            onClick={() => onConfirm(description.trim())}
            disabled={isSubmitting}
          >
            {confirmLabel(override, isSubmitting, t)}
          </button>
        </div>
      </dialog>
    </div>
  );
}