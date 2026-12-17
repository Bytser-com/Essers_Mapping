// Proposals overview on Home – unit tests for the table (src/components/ProposalTable.tsx).
// Every test name starts with its Jira test case (TC-57-xx).
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes, useParams } from 'react-router-dom'
import { describe, expect, it, vi } from 'vitest'
import ProposalTable from '../../components/ProposalTable'
import { formatUploadedAt, type Proposal } from '../../services/proposalOverviewService'

function proposal(overrides: Partial<Proposal> = {}): Proposal {
  return {
    id: 'ostavel/v1',
    customer: 'Ostavel',
    version: 1,
    proposal_type: 'inbound',
    uploaded_at: '2026-10-30T13:30:00+01:00',
    status: 'READY_FOR_REVIEW',
    ai_status: null,
    can_open: true,
    ...overrides,
  }
}

function rows() {
  // The first row is the header
  return screen.getAllByRole('row').slice(1)
}

describe('ProposalTable', () => {
  it('TC-57-04 shows the columns KLANT, VERSIE, TYPE, GEÜPLOAD OP, STATUS, AI-STATUS and ACTIE', () => {
    render(<ProposalTable proposals={[proposal()]} />)

    const headers = screen.getAllByRole('columnheader').map((header) => header.textContent)
    expect(headers).toEqual(['KLANT', 'VERSIE', 'TYPE', 'GEÜPLOAD OP', 'STATUS', 'AI-STATUS', 'ACTIE'])
  })

  it('TC-57-04 one row per proposal with customer, version, upload time and status', () => {
    render(
      <ProposalTable
        proposals={[
          proposal(),
          proposal({ id: 'brunos/v3', customer: 'Brunos', version: 3, status: 'IN_REVIEW' }),
        ]}
      />,
    )

    expect(rows()).toHaveLength(2)
    const first = within(rows()[0]!)
    expect(first.getByText('Ostavel')).toBeInTheDocument()
    expect(first.getByText('v1')).toBeInTheDocument()
    expect(first.getByText(formatUploadedAt('2026-10-30T13:30:00+01:00'))).toBeInTheDocument()
    expect(first.getByText('Klaar om na te kijken')).toBeInTheDocument()
    const second = within(rows()[1]!)
    expect(second.getByText('Brunos')).toBeInTheDocument()
    expect(second.getByText('v3')).toBeInTheDocument()
    expect(second.getByText('In review')).toBeInTheDocument()
  })

  it.each([
    ['AI_GENERATING', 'AI maakt voorstel'],
    ['READY_FOR_REVIEW', 'Klaar om na te kijken'],
    ['IN_REVIEW', 'In review'],
    ['In review', 'In review'],
    ['in review', 'In review'],
    ['Klaar om na te kijken', 'Klaar om na te kijken'],
    ['AI_CHECKING_REVIEW', 'AI-controle bezig'],
    ['RETURNED', 'Teruggestuurd'],
  ] as const)('TC-57-05 status %s is shown as "%s"', (status, label) => {
    render(<ProposalTable proposals={[proposal({ status: status as unknown as Proposal['status'] })]} />)

    expect(within(rows()[0]!).getByText(label)).toBeInTheDocument()
  })

  it.each([
    ['RUNNING', 'Bezig'],
    ['FAILED', 'Mislukt'],
    [null, '—'],
  ] as const)('TC-57-05 AI status %s is shown as "%s"', (aiStatus, label) => {
    render(<ProposalTable proposals={[proposal({ ai_status: aiStatus })]} />)

    expect(within(rows()[0]!).getByText(label)).toBeInTheDocument()
  })

  it('TC-57-06 "Openen" is always enabled, also while the AI is making the proposal', () => {
    render(
      <ProposalTable
        proposals={[
          proposal({ id: 'busy/v1', customer: 'Busy', status: 'AI_GENERATING', ai_status: 'RUNNING' }),
          proposal({ id: 'ready/v1', customer: 'Ready' }),
        ]}
      />,
    )

    expect(within(rows()[0]!).getByRole('button', { name: 'Openen' })).toBeEnabled()
    expect(within(rows()[1]!).getByRole('button', { name: 'Openen' })).toBeEnabled()
  })

  it('TC-57-06 "Openen" goes to the page of that customer', async () => {
    function CustomerPage() {
      const { customer } = useParams()
      return <p>Pagina van {customer}</p>
    }
    render(
      <MemoryRouter initialEntries={['/']}>
        <Routes>
          <Route path="/" element={<ProposalTable proposals={[proposal({ id: 'voorbeeldbedrijf-a/v2' })]} />} />
          <Route path="/proposals/:customer" element={<CustomerPage />} />
        </Routes>
      </MemoryRouter>,
    )

    await userEvent.click(screen.getByRole('button', { name: 'Openen' }))

    expect(screen.getByText('Pagina van voorbeeldbedrijf-a')).toBeInTheDocument()
  })

  it('TC-57-06 "Openen" navigates even when AI is making the proposal', async () => {
    function CustomerPage() {
      const { customer } = useParams()
      return <p>Pagina van {customer}</p>
    }
    render(
      <MemoryRouter initialEntries={['/']}>
        <Routes>
          <Route
            path="/"
            element={<ProposalTable proposals={[proposal({ id: 'busy/v1', customer: 'busy', status: 'AI_GENERATING' })]} />}
          />
          <Route path="/proposals/:customer" element={<CustomerPage />} />
        </Routes>
      </MemoryRouter>,
    )

    await userEvent.click(screen.getByRole('button', { name: 'Openen' }))

    expect(screen.getByText('Pagina van busy')).toBeInTheDocument()
  })

  it('TC-57-06 without a router "Openen" is still shown and enabled', () => {
    render(<ProposalTable proposals={[proposal()]} />)

    expect(screen.getByRole('button', { name: 'Openen' })).toBeEnabled()
  })

  it('TC-57-09 an empty list shows only the header', () => {
    render(<ProposalTable proposals={[]} />)

    expect(rows()).toHaveLength(0)
  })
})

// Story IT2627T06-155: "Opnieuw proberen" for a failed AI run
describe('ProposalTable retry menu', () => {
  const arrow = (row: HTMLElement) => within(row).queryByRole('button', { name: 'Meer opties voor opnieuw proberen' })

  it.each([
    ['AI_GENERATING', 'FAILED'],
    ['RETURNED', 'FAILED'],
    ['IN_REVIEW', 'FAILED'],
  ] as const)('TC-155 a %s proposal with AI status %s shows "Openen" and the arrow', (status, aiStatus) => {
    render(<ProposalTable proposals={[proposal({ status, ai_status: aiStatus })]} onRetry={vi.fn()} />)

    const row = rows()[0]!
    expect(within(row).getByRole('button', { name: 'Openen' })).toBeEnabled()
    expect(arrow(row)).toBeEnabled()
  })

  it.each([
    ['AI_GENERATING', 'RUNNING'],
    ['READY_FOR_REVIEW', null],
    ['IN_REVIEW', null],
    ['RETURNED', null],
    ['AI_CHECKING_REVIEW', 'RUNNING'],
    ['READY_FOR_REVIEW', 'FAILED'],
  ] as const)('TC-155 a %s proposal with AI status %s only shows "Openen"', (status, aiStatus) => {
    render(<ProposalTable proposals={[proposal({ status, ai_status: aiStatus })]} onRetry={vi.fn()} />)

    const row = rows()[0]!
    expect(within(row).getByRole('button', { name: 'Openen' })).toBeInTheDocument()
    expect(arrow(row)).not.toBeInTheDocument()
    expect(within(row).queryByRole('button', { name: 'Opnieuw proberen' })).not.toBeInTheDocument()
  })

  it('TC-155 without onRetry a failed proposal only shows "Openen"', () => {
    render(<ProposalTable proposals={[proposal({ status: 'AI_GENERATING', ai_status: 'FAILED' })]} />)

    expect(arrow(rows()[0]!)).not.toBeInTheDocument()
  })

  it('TC-155 the arrow controls the menu with "Opnieuw proberen"', () => {
    render(<ProposalTable proposals={[proposal({ id: 'ostavel/v1/inbound', status: 'IN_REVIEW', ai_status: 'FAILED' })]} onRetry={vi.fn()} />)

    const target = arrow(rows()[0]!)!.getAttribute('popovertarget')
    expect(target).toBe('retry-menu-ostavel-v1-inbound')
    const menu = document.getElementById(target!)!
    expect(menu).toHaveAttribute('popover')
    expect(within(menu).getByRole('button', { name: 'Opnieuw proberen' })).toBeInTheDocument()
  })

  it('TC-155 clicking the arrow and "Opnieuw proberen" calls onRetry with that proposal', async () => {
    const onRetry = vi.fn()
    const failed = proposal({ id: 'brunos/v2/inbound', customer: 'Brunos', version: 2, status: 'RETURNED', ai_status: 'FAILED' })
    render(<ProposalTable proposals={[proposal(), failed]} onRetry={onRetry} />)

    const row = rows()[1]!
    await userEvent.click(arrow(row)!)
    await userEvent.click(within(row).getByRole('button', { name: 'Opnieuw proberen' }))

    expect(onRetry).toHaveBeenCalledTimes(1)
    expect(onRetry).toHaveBeenCalledWith(failed)
  })

  it('TC-155 the arrow is disabled while that proposal is being retried', () => {
    render(
      <ProposalTable
        proposals={[
          proposal({ id: 'ostavel/v1/inbound', status: 'AI_GENERATING', ai_status: 'FAILED' }),
          proposal({ id: 'brunos/v1/inbound', customer: 'Brunos', status: 'IN_REVIEW', ai_status: 'FAILED' }),
        ]}
        onRetry={vi.fn()}
        retryingIds={new Set(['ostavel/v1/inbound'])}
      />,
    )

    expect(arrow(rows()[0]!)).toBeDisabled()
    expect(arrow(rows()[1]!)).toBeEnabled()
    expect(within(rows()[0]!).getByRole('button', { name: 'Openen' })).toBeEnabled()
  })
})

