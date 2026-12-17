import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { MemoryRouter } from 'react-router-dom'
import ApprovalToast from '../../components/ApprovalToast'
import { useProposalStore } from '../../stores/proposalStore'

describe('ApprovalToast', () => {
  beforeEach(() => {
    useProposalStore.setState({ approvalToast: null, approvalMessage: null, approvingKeys: [] })
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('renders nothing when there is no toast', () => {
    render(<ApprovalToast />)
    expect(screen.queryByTestId('approval-toast')).not.toBeInTheDocument()
  })

  it('renders a success toast and auto-dismisses after 10 seconds', () => {
    vi.useFakeTimers()
    useProposalStore.setState({
      approvalToast: {
        type: 'success',
        title: 'Voorstel goedgekeurd',
        message: 'Omgezet naar mapping package.',
      },
    })

    render(<ApprovalToast />)

    expect(screen.getByTestId('approval-toast')).toBeInTheDocument()
    expect(screen.getByText('Voorstel goedgekeurd')).toBeInTheDocument()

    act(() => {
      vi.advanceTimersByTime(10_000)
    })

    expect(screen.queryByTestId('approval-toast')).not.toBeInTheDocument()
  })

  it('keeps rejection error toasts open until manually dismissed and clears approvalMessage too', async () => {
    const errorMsg = {
      type: 'error' as const,
      title: 'Voorstel afgekeurd',
      message: 'Inconsistenties gevonden door de AI.',
    }
    useProposalStore.setState({
      approvalToast: errorMsg,
      approvalMessage: errorMsg,
    })

    render(<ApprovalToast />)

    expect(screen.getByRole('alert')).toHaveTextContent('Voorstel afgekeurd')
    expect(screen.getByRole('alert')).toHaveTextContent('Inconsistenties gevonden door de AI.')

    await userEvent.click(screen.getByRole('button', { name: 'Melding sluiten' }))
    expect(screen.queryByTestId('approval-toast')).not.toBeInTheDocument()
    expect(useProposalStore.getState().approvalMessage).toBeNull()
  })

  it('shows an in-progress toast while a background approval is running', () => {
    useProposalStore.setState({
      approvingKeys: ['nouryon::v1::inbound'],
    })

    render(<ApprovalToast />)

    expect(screen.getByTestId('approval-in-progress-toast')).toBeInTheDocument()
    expect(screen.getByRole('status')).toHaveTextContent('Goedkeuring bezig…')
  })
})

describe('ApprovalToast after the banner on the Proposals page', () => {
  const result = { type: 'success' as const, title: 'Voorstel goedgekeurd', message: 'Omgezet naar mapping package.' }

  beforeEach(() => {
    useProposalStore.setState({ approvalToast: result, approvalMessage: result, approvingKeys: [] })
  })

  it('drops the toast on the Proposals page but keeps the banner message', () => {
    render(
      <MemoryRouter initialEntries={['/']}>
        <ApprovalToast />
      </MemoryRouter>,
    )

    expect(useProposalStore.getState().approvalToast).toBeNull()
    expect(useProposalStore.getState().approvalMessage).toEqual(result)
  })

  it('does not show the same result again on another page afterwards', () => {
    const { unmount } = render(
      <MemoryRouter initialEntries={['/']}>
        <ApprovalToast />
      </MemoryRouter>,
    )
    unmount()

    render(
      <MemoryRouter initialEntries={['/version-control']}>
        <ApprovalToast />
      </MemoryRouter>,
    )

    expect(screen.queryByTestId('approval-toast')).not.toBeInTheDocument()
  })
})
