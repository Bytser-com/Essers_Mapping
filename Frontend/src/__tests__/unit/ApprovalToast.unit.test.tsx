import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import ApprovalToast from '../../components/ApprovalToast'
import { useProposalStore } from '../../stores/proposalStore'

describe('ApprovalToast', () => {
  beforeEach(() => {
    useProposalStore.setState({ approvalToast: null })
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

  it('keeps rejection error toasts open until manually dismissed', async () => {
    useProposalStore.setState({
      approvalToast: {
        type: 'error',
        title: 'Voorstel afgekeurd',
        message: 'Inconsistenties gevonden door de AI.',
      },
    })

    render(<ApprovalToast />)

    expect(screen.getByRole('alert')).toHaveTextContent('Voorstel afgekeurd')
    expect(screen.getByRole('alert')).toHaveTextContent('Inconsistenties gevonden door de AI.')

    await userEvent.click(screen.getByRole('button', { name: 'Melding sluiten' }))
    expect(screen.queryByTestId('approval-toast')).not.toBeInTheDocument()
  })
})
