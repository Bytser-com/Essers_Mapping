// Background approval (story 321): the approval keeps running after the page navigates away.
// When it finishes, only the approved proposal may be cleared or get the error.
import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('../../services/proposalService', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../services/proposalService')>()),
  getProposal: vi.fn(),
  approveProposal: vi.fn(),
}))
vi.mock('../../stores/homeStore', () => ({
  useHomeStore: { getState: () => ({ fetchProposals: vi.fn() }) },
}))

import { approveProposal, getProposal } from '../../services/proposalService'
import { useProposalStore } from '../../stores/proposalStore'
import type { Proposal } from '../../types/proposal'

function proposal(klant: string, versie = 1): Proposal {
  return { klant, versie, status: 'In review', proposalType: 'inbound', geupload: '2026-12-17T10:00:00', mappings: [] }
}

// Approval of A that only finishes when the test says so
function pendingApproval() {
  let finish!: () => void
  let fail!: (error: Error) => void
  vi.mocked(approveProposal).mockReturnValue(
    new Promise<void>((resolve, reject) => {
      finish = resolve
      fail = reject
    }),
  )
  return { finish: () => finish(), fail: (message: string) => fail(new Error(message)) }
}

describe('proposalStore – background approval', () => {
  beforeEach(() => {
    vi.mocked(approveProposal).mockReset()
    vi.mocked(getProposal).mockReset()
    useProposalStore.setState({ proposal: proposal('Klant A'), actionError: null, approvingKeys: [], approvalToast: null })
  })

  it('keeps proposal B open when the approval of A finishes', async () => {
    const approval = pendingApproval()
    const done = useProposalStore.getState().approveProposal('klant-a', 'v1', 'Nagekeken')

    vi.mocked(getProposal).mockResolvedValue(proposal('Klant B'))
    await useProposalStore.getState().fetchProposal('klant-b', 'inbound')
    approval.finish()
    await done

    expect(useProposalStore.getState().proposal).toMatchObject({ klant: 'Klant B' })
    expect(useProposalStore.getState().approvalToast?.type).toBe('success')
  })

  it('does not show the error of A on proposal B', async () => {
    const approval = pendingApproval()
    const done = useProposalStore.getState().approveProposal('klant-a', 'v1', 'Nagekeken')

    vi.mocked(getProposal).mockResolvedValue(proposal('Klant B'))
    await useProposalStore.getState().fetchProposal('klant-b', 'inbound')
    approval.fail('AI-controle mislukt')
    await done

    expect(useProposalStore.getState().actionError).toBeNull()
    expect(useProposalStore.getState().approvalToast).toMatchObject({ type: 'error', message: 'AI-controle mislukt' })
  })

  it('still clears proposal A when it is open again, also after a reload', async () => {
    const approval = pendingApproval()
    const done = useProposalStore.getState().approveProposal('klant-a', 'v1', 'Nagekeken')

    vi.mocked(getProposal).mockResolvedValue(proposal('Klant A'))
    await useProposalStore.getState().fetchProposal('klant-a', 'inbound')
    approval.finish()
    await done

    expect(useProposalStore.getState().proposal).toBeNull()
  })

  it('shows the error on proposal A when the analyst stays there', async () => {
    const approval = pendingApproval()
    const done = useProposalStore.getState().approveProposal('klant-a', 'v1', 'Nagekeken')
    approval.fail('AI-controle mislukt')
    await done

    expect(useProposalStore.getState().actionError).toBe('AI-controle mislukt')
  })
})
