// Calls the upload endpoint of the Mapping Proposal API (POST /upload).
// The endpoint lives in Mapping_Proposal/routers/upload.py. All files of one upload are
// sent together with the customer name and the proposal type, so the AI makes one proposal
// for them: the backend stores them in one folder in Mapping_Proposal/data/source/ and the
// AI starts automatically.
//
// Like services/proposalOverviewService.ts the request goes through /api/proposal: in Kubernetes the
// frontend proxies it to the backend, locally vite.config.js does the same.
import { t } from '../i18n'
import { authFetch } from './authFetch'

const API_URL = '/api/proposal'

export async function uploadInterface(customerName: string, proposalType: string, files: File[]): Promise<void> {
  const body = new FormData()
  body.append('customer_name', customerName)
  body.append('proposal_type', proposalType)
  for (const file of files) {
    body.append('files', file)
  }

  // fetch only fails here when the API cannot be reached (not started, wrong URL)
  const res = await authFetch(`${API_URL}/upload`, { method: 'POST', body }).catch(() => {
    throw new Error(t('errors.uploadServerUnreachable'))
  })
  if (!res.ok) {
    // The API sends the reason in "detail", e.g. "Upload mislukt: dit is geen XML-bestand."
    const data = await res.json().catch(() => null)
    throw new Error(data?.detail ?? t('errors.uploadFailedStatus', { status: res.status }))
  }
}

// Starts generating a failed proposal again with the same interfaces and version (story IT2627T06-155)
export async function retryProposalGeneration(customer: string, version: number, proposalType: string): Promise<void> {
  const params = new URLSearchParams({ customer, version: String(version), proposalType })
  const res = await authFetch(`${API_URL}/ai-retry?${params.toString()}`, { method: 'POST' }).catch(() => {
    throw new Error('Opnieuw proberen mislukt: de server is niet bereikbaar.')
  })
  if (!res.ok) {
    const data = await res.json().catch(() => null)
    throw new Error(data?.detail ?? `Opnieuw proberen mislukt (status ${res.status}).`)
  }
  const data = await res.json().catch(() => null)
  if (data?.retried_count === 0) {
    throw new Error('Opnieuw proberen mislukt: het voorstel werd niet gevonden.')
  }
}