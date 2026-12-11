// Proposals overview on Home – integration test: the Home page, the overview component and
// the real API service together. Only the network (fetch) is replaced by a fake backend that
// answers like the Mapping_Proposal API. Every test name starts with its Jira test case (TC-57-xx).
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import Home from '../../pages/Home'
import type { Proposal } from '../../services/proposalOverviewService'
import { useHomeStore } from '../../stores/homeStore'

const brunos: Proposal = {
  id: 'brunos/v1',
  customer: 'Brunos',
  version: 1,
  uploaded_at: '2026-11-10T09:39:02+00:00',
  status: 'READY_FOR_REVIEW',
  ai_status: null,
  can_open: true,
}
const ostavelBusy: Proposal = {
  id: 'ostavel/v1',
  customer: 'Ostavel',
  version: 1,
  uploaded_at: '2026-11-10T10:00:00+00:00',
  status: 'AI_GENERATING',
  ai_status: 'RUNNING',
  can_open: false,
}

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
}

// Fake backend: GET /api/version-control/proposals returns the current list; POST /upload adds a row.
function fakeBackend(initial: Proposal[]) {
  let proposals = [...initial]
  const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
    if (url.endsWith('/proposals')) return json({ total: proposals.length, proposals })
    if (url.endsWith('/upload') && init?.method === 'POST') {
      proposals = [ostavelBusy, ...proposals]
      return json({ upload_id: 'x', customer: 'Ostavel', files: ['order.xml'] }, 201)
    }
    return json({ detail: 'not found' }, 404)
  })
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

beforeEach(() => {
  // Every test starts with an empty store: the list of the previous test must not stay behind
  useHomeStore.setState({
    proposalList: null, loading: false, error: null, uploadError: null, waitUntil: 0,
    retryingIds: new Set(), retryError: null,
  })
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('Home – proposals overview', () => {
  it('TC-57-02 Home loads the proposals from the API and shows them under "Proposals"', async () => {
    const fetchMock = fakeBackend([brunos])
    render(
      <MemoryRouter>
        <Home />
      </MemoryRouter>,
    )

    const row = (await screen.findByText('Brunos')).closest('tr') as HTMLElement
    expect(within(row).getByText('v1')).toBeInTheDocument()
    expect(within(row).getByText('Klaar om na te kijken')).toBeInTheDocument()
    expect(screen.getByTestId('proposal-count')).toHaveTextContent('1')
    expect(fetchMock).toHaveBeenCalledWith('/api/version-control/proposals', expect.anything())
  })

  it('TC-57-08 after an upload the new proposal appears in the list without reloading the page', async () => {
    fakeBackend([brunos])
    render(
      <MemoryRouter>
        <Home />
      </MemoryRouter>,
    )
    await screen.findByText('Brunos')

    await userEvent.type(screen.getByLabelText('Klantnaam'), 'Ostavel')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'Outbound')
    await userEvent.upload(screen.getByTestId('file-input'), new File(['<root />'], 'order.xml', { type: 'text/xml' }))
    await userEvent.click(screen.getByRole('button', { name: 'Uploaden' }))

    const row = (await screen.findByText('Ostavel', { selector: 'td' })).closest('tr') as HTMLElement
    expect(within(row).getByText('AI maakt voorstel')).toBeInTheDocument()
    expect(within(row).getByText('Bezig')).toBeInTheDocument()
    expect(within(row).getByRole('button', { name: 'Openen' })).toBeEnabled()
    expect(screen.getByTestId('proposal-count')).toHaveTextContent('2')
  })

  it('TC-57-06 "Openen" on Home goes to the page of that customer', async () => {
    fakeBackend([brunos])
    render(
      <MemoryRouter initialEntries={['/']}>
        <Routes>
          <Route path="/" element={<Home />} />
          <Route path="/proposals/:customer" element={<p>Pagina van de klant</p>} />
        </Routes>
      </MemoryRouter>,
    )

    await userEvent.click(await screen.findByRole('button', { name: 'Openen' }))

    expect(screen.getByText('Pagina van de klant')).toBeInTheDocument()
  })

  it('TC-57-10 Home shows the error message when the backend cannot be reached', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')))
    render(
      <MemoryRouter>
        <Home />
      </MemoryRouter>,
    )

    expect(await screen.findByText('De proposals konden niet geladen worden.')).toBeInTheDocument()
  })

  it('shows "In review" status in the overview when backend returns status "In review"', async () => {
    const rawProposal = {
      company: 'vanroey',
      latestVersion: 'v2',
      createdDate: '2026-11-10T09:39:02+00:00',
      status: 'In review',
    }
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        json([rawProposal])
      )
    )

    render(
      <MemoryRouter>
        <Home />
      </MemoryRouter>,
    )

    const row = (await screen.findByText('vanroey', { selector: 'td' })).closest('tr') as HTMLElement
    expect(within(row).getByText('In review')).toBeInTheDocument()
  })
})

// Story IT2627T06-155: retry a failed AI run from the overview
describe('Home – retry a failed AI run', () => {
  const generationFailed: Proposal = {
    ...ostavelBusy, id: 'ostavel/v1/inbound', proposal_type: 'inbound', ai_status: 'FAILED',
  }
  const reviewFailed: Proposal = {
    ...brunos, id: 'brunos/v2/outbound', version: 2, proposal_type: 'outbound', status: 'IN_REVIEW', ai_status: 'FAILED',
  }
  const arrow = (row: HTMLElement) => within(row).queryByRole('button', { name: 'Meer opties voor opnieuw proberen' })
  const rowOf = async (customer: string) => (await screen.findByText(customer, { selector: 'td' })).closest('tr') as HTMLElement

  // Fake backend: the list, and both /ai-retry endpoints. A successful retry sets the row to RUNNING.
  function retryBackend(initial: Proposal[], retryAnswer: () => Response = () => json({ status: 'ok', retried_count: 1 })) {
    let proposals = [...initial]
    const retries: string[] = []
    const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
      if (url.endsWith('/proposals')) return json({ total: proposals.length, proposals })
      if (url.includes('/ai-retry') && init?.method === 'POST') {
        retries.push(url)
        const answer = retryAnswer()
        if (answer.ok) {
          const body = await answer.clone().json()
          if (body.retried_count > 0) {
            proposals = proposals.map((p) => (p.ai_status === 'FAILED' ? { ...p, ai_status: 'RUNNING' } : p))
          }
        }
        return answer
      }
      return json({ detail: 'not found' }, 404)
    })
    vi.stubGlobal('fetch', fetchMock)
    return retries
  }

  async function clickRetry(customer: string) {
    const row = await rowOf(customer)
    await userEvent.click(arrow(row)!)
    await userEvent.click(within(row).getByRole('button', { name: 'Opnieuw proberen' }))
    await waitFor(() => expect(useHomeStore.getState().retryingIds.size).toBe(0))
  }

  function renderHome() {
    render(
      <MemoryRouter>
        <Home />
      </MemoryRouter>,
    )
  }

  it('TC-155 a failed generation is sent to the Mapping_Proposal API and the row shows "Bezig"', async () => {
    const retries = retryBackend([generationFailed])
    renderHome()

    await clickRetry('Ostavel')

    expect(retries).toEqual(['/api/proposal/ai-retry?customer=ostavel&version=1&proposalType=inbound'])
    const row = await rowOf('Ostavel')
    expect(await within(row).findByText('Bezig')).toBeInTheDocument()
    expect(arrow(row)).not.toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('TC-155 a failed AI review is sent to the converter API with the version folder', async () => {
    const retries = retryBackend([reviewFailed])
    renderHome()

    await clickRetry('Brunos')

    expect(retries).toEqual(['/api/converter/ai-retry?company=brunos&version=v2&proposalType=outbound'])
    expect(await within(await rowOf('Brunos')).findByText('Bezig')).toBeInTheDocument()
  })

  it('TC-155 shows the error and keeps the arrow when nothing was retried', async () => {
    retryBackend([generationFailed], () => json({ status: 'ok', retried_count: 0 }))
    renderHome()

    await clickRetry('Ostavel')

    expect(await screen.findByRole('alert')).toHaveTextContent('Opnieuw proberen mislukt: het voorstel werd niet gevonden.')
    const row = await rowOf('Ostavel')
    expect(within(row).getByText('Mislukt')).toBeInTheDocument()
    expect(arrow(row)).toBeEnabled()
  })

  it('TC-155 shows the backend detail when the retry request fails', async () => {
    retryBackend([reviewFailed], () => json({ detail: 'Storage niet bereikbaar' }, 502))
    renderHome()

    await clickRetry('Brunos')

    expect(await screen.findByRole('alert')).toHaveTextContent('Storage niet bereikbaar')
    expect(arrow(await rowOf('Brunos'))).toBeEnabled()
  })
})

