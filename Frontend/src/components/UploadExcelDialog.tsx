import { useRef, useState, type ChangeEvent, type DragEvent } from 'react'
import iconUpload from '../assets/home/icon-upload.svg'
import { useTranslation } from '../i18n'
import { isExcelFile } from '../services/proposalService'

type UploadExcelDialogProps = {
  onCancel: () => void
  onUpload: (file: File) => void
}

// "Aangepaste Excel uploaden" on the proposal page: the analist replaces the proposal with the
// Excel they reviewed. Only a real .xlsx is accepted, checked on its content (magic bytes and the
// OOXML workbook entry), not on the file name; anything else is refused before it is sent.
export default function UploadExcelDialog({ onCancel, onUpload }: Readonly<UploadExcelDialogProps>) {
  const { t } = useTranslation()
  const fileInputRef = useRef<HTMLInputElement>(null)
  const [selectedFile, setSelectedFile] = useState<File | null>(null)
  const [fileError, setFileError] = useState<string | null>(null)

  async function chooseFile(file: File | null) {
    if (!file) {
      setFileError(null)
      setSelectedFile(null)
      return
    }
    const valid = await isExcelFile(file)
    if (!valid) {
      setSelectedFile(null)
      setFileError(t('errors.excelOnly'))
      return
    }
    setFileError(null)
    setSelectedFile(file)
  }

  function handleFileChange(e: ChangeEvent<HTMLInputElement>) {
    void chooseFile(e.target.files?.[0] ?? null)
    // Cleared so choosing the same file again still triggers onChange
    e.target.value = ''
  }

  function handleDrop(e: DragEvent<HTMLDivElement>) {
    e.preventDefault()
    void chooseFile(e.dataTransfer.files[0] ?? null)
  }

  return (
    <div className="dialog-backdrop-enter fixed inset-0 z-50 flex items-center justify-center bg-anthracite/45">
      <dialog
        open
        aria-labelledby="upload-dialog-title"
        className="dialog-panel-enter static flex flex-col gap-4 w-140 max-w-[calc(100vw-32px)] m-0 p-7 rounded-large bg-surface"
      >
        <h2 id="upload-dialog-title" className="m-0 font-title text-xl font-bold">
          {t('proposalPage.uploadDialogTitle')}
        </h2>

        {/* Drop zone: preventDefault on dragover is needed, otherwise the browser opens the file */}
        <div
          className="flex flex-col items-center gap-2 px-5 py-4.5 border border-dashed border-mid-grey rounded-[10px] bg-background"
          onDragOver={(e) => e.preventDefault()}
          onDrop={handleDrop}
        >
          <img src={iconUpload} alt="" width={26} height={26} />
          <span className="text-[13px] font-semibold">{t('proposalPage.uploadDialogDrop')}</span>
          <button type="button" className="btn" onClick={() => fileInputRef.current?.click()}>
            {t('proposalPage.uploadDialogChooseFile')}
          </button>
          {fileError ? (
            <span role="alert" className="text-xs font-semibold text-red">
              {fileError}
            </span>
          ) : (
            <span className="text-xs text-grey">
              {selectedFile ? selectedFile.name : t('proposalPage.uploadDialogExcelOnly')}
            </span>
          )}
          <input
            ref={fileInputRef}
            type="file"
            className="hidden"
            onChange={handleFileChange}
          />
        </div>

        <div className="flex justify-end gap-2.5">
          <button type="button" className="btn" onClick={onCancel}>
            {t('common.cancel')}
          </button>
          <button
            type="button"
            className="btn btn--primary"
            onClick={() => selectedFile && onUpload(selectedFile)}
            disabled={!selectedFile}
          >
            {t('common.upload')}
          </button>
        </div>
      </dialog>
    </div>
  )
}
