import { useState } from 'react'
import { useTranslation } from '../i18n'

type DeleteProposalDialogProps = {
  // Name the analist has to type to confirm, so a proposal is never deleted by one click
  confirmName: string
  isDeleting: boolean
  onCancel: () => void
  onConfirm: (typedName: string) => void
}

// "Voorstel verwijderen" on the proposal page; the backend checks the typed name again
export default function DeleteProposalDialog({ confirmName, isDeleting, onCancel, onConfirm }: Readonly<DeleteProposalDialogProps>) {
  const { t } = useTranslation()
  const [typedName, setTypedName] = useState('')

  return (
    <div className="dialog-backdrop-enter fixed inset-0 z-50 flex items-center justify-center bg-anthracite/45">
      <dialog
        open
        aria-labelledby="delete-dialog-title"
        className="dialog-panel-enter static flex flex-col gap-4 w-120 max-w-[calc(100vw-32px)] m-0 p-7 rounded-large bg-red-light border border-red/30 shadow-lg"
      >
        <h2 id="delete-dialog-title" className="m-0 font-title text-xl font-bold text-red">
          {t('proposalPage.deleteDialogTitle')}
        </h2>

        <p className="m-0 text-sm text-grey">
          {t('proposalPage.deleteDialogBody')}
        </p>

        <div className="flex flex-col gap-1.5">
          <label htmlFor="delete-check-input" className="text-xs font-semibold text-anthracite">
            {t('proposalPage.deleteDialogPrompt')} <strong>{confirmName}</strong> {t('proposalPage.deleteDialogConfirmSuffix')}
          </label>
          <input
            id="delete-check-input"
            type="text"
            value={typedName}
            onChange={(e) => setTypedName(e.target.value)}
            placeholder={confirmName}
            className="px-3.5 py-2.5 border border-line-grey rounded-small bg-surface text-sm text-anthracite outline-none focus:border-anthracite"
            disabled={isDeleting}
            autoFocus
          />
        </div>

        <div className="flex justify-end gap-2.5">
          <button type="button" className="btn" onClick={onCancel} disabled={isDeleting}>
            {t('common.cancel')}
          </button>
          <button
            type="button"
            className="btn btn--danger"
            onClick={() => onConfirm(typedName)}
            disabled={isDeleting || !typedName}
          >
            {isDeleting ? t('proposalPage.deleteDialogDeleting') : t('proposalPage.deleteDialogProceed')}
          </button>
        </div>
      </dialog>
    </div>
  )
}
