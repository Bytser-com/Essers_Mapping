import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Mock, MockInstance } from 'vitest'
import ProposalPage from '../../pages/ProposalPage'
import ApproveProposalDialog from '../../components/ApproveProposalDialog'
import Home from '../../pages/Home'
import { approveProposal, deleteProposal, getProposalFile } from '../../services/proposalService'
import { useProposalStore } from '../../stores/proposalStore'
import type { Proposal } from '../../types/proposal'

vi.mock('../../services/proposalService', () => ({
  getProposal: vi.fn(),
  getProposalFile: vi.fn(),
  uploadProposalFile: vi.fn(),
  approveProposal: vi.fn(),
  deleteProposal: vi.fn(),
}))

const PROPOSAL: Proposal = {
  klant: 'brunos',
  versie: 2,
  proposalType: 'inbound',
  status: 'In review',
  statusCode: 'IN_REVIEW',
  geupload: '2026-10-30T10:00:00',
  mappings: [{ id: 'MP-001', bronveld: 'Klant/Nummer', doelveld: 'Klantnummer', zekerheid: 92, opmerking: '' }],
}

const FILE = {
  company: 'brunos',
  version: 'v2',
  filename: 'MProposal-brunos_V2.xlsx',
  fullPath: '/Proposals/brunos/v2/MProposal-brunos_V2.xlsx',
  contentType: 'application/test',
  sizeBytes: 5,
  createdDate: '2026-10-30T10:00:00',
  createdBy: 'ai',
  fileContentBase64: btoa('hello'),
}

type Props = Parameters<typeof ProposalPage>[0]

function renderPage(props: Props = {}, url = '/proposals/brunos') {
  render(
    <MemoryRouter initialEntries={[url]}>
      <Routes>
        <Route path="/proposals/:company" element={<ProposalPage {...props} />} />
        <Route path="/proposals" element={<ProposalPage {...props} />} />
        <Route path="/" element={<Home />} />
      </Routes>
    </MemoryRouter>,
  )
}

describe('ProposalPage actions', () => {
  let createObjectURL: Mock<(blob: Blob) => string>
  let revokeObjectURL: Mock<(url: string) => void>
  let anchorClick: MockInstance<() => void>

  beforeEach(() => {
    useProposalStore.setState({
      proposal: PROPOSAL,
      loading: false,
      error: null,
      approvingKeys: [],
      approvalMessage: null,
      approvalToast: null,
      fetchProposal: vi.fn(),
    })
    // jsdom has no object URLs and does not navigate on a link click
    createObjectURL = vi.fn<(blob: Blob) => string>(() => 'blob:test')
    revokeObjectURL = vi.fn<(url: string) => void>()
    Object.assign(URL, { createObjectURL, revokeObjectURL })
    anchorClick = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
  })

  afterEach(() => {
    vi.mocked(getProposalFile).mockReset()
    vi.restoreAllMocks()
  })

  it('calls onDownload instead of downloading itself', async () => {
    // Arrange
    const onDownload = vi.fn()
    renderPage({ onDownload })

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Download Excel' }))

    // Assert
    expect(onDownload).toHaveBeenCalledTimes(1)
    expect(getProposalFile).not.toHaveBeenCalled()
  })

  it('downloads the Excel of the shown version', async () => {
    // Arrange
    vi.mocked(getProposalFile).mockResolvedValue(FILE)
    renderPage()

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Download Excel' }))

    // Assert
    await waitFor(() => expect(anchorClick).toHaveBeenCalledTimes(1))
    expect(getProposalFile).toHaveBeenCalledWith('brunos', 'v2', 'inbound')
    const blob = createObjectURL.mock.calls[0]?.[0] as Blob
    expect(blob.type).toBe('application/test')
    expect(blob.size).toBe(5)
    const link = anchorClick.mock.contexts[0] as unknown as HTMLAnchorElement
    expect(link.download).toBe('MProposal-brunos_V2.xlsx')
    expect(link.href).toBe('blob:test')
    expect(revokeObjectURL).toHaveBeenCalledWith('blob:test')
    expect(document.querySelector('a[download]')).toBeNull()
  })

  it('uses a default file name and Excel type when the API leaves them out', async () => {
    // Arrange
    vi.mocked(getProposalFile).mockResolvedValue({ ...FILE, filename: '', contentType: '' })
    renderPage()

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Download Excel' }))

    // Assert
    await waitFor(() => expect(anchorClick).toHaveBeenCalledTimes(1))
    const blob = createObjectURL.mock.calls[0]?.[0] as Blob
    expect(blob.type).toBe('application/vnd.openxmlformats-officedocument.spreadsheetml.sheet')
    const link = anchorClick.mock.contexts[0] as unknown as HTMLAnchorElement
    expect(link.download).toBe('MProposal-brunos_v2.xlsx')
  })

  it('does nothing when the file has no content', async () => {
    // Arrange
    vi.mocked(getProposalFile).mockResolvedValue({ ...FILE, fileContentBase64: '' })
    renderPage()

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Download Excel' }))

    // Assert
    await waitFor(() => expect(getProposalFile).toHaveBeenCalled())
    expect(createObjectURL).not.toHaveBeenCalled()
    expect(anchorClick).not.toHaveBeenCalled()
  })

  it('logs an error when the file cannot be fetched', async () => {
    // Arrange
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})
    const error = new Error('Bestand kon niet worden opgehaald (status 500)')
    vi.mocked(getProposalFile).mockRejectedValue(error)
    renderPage()

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Download Excel' }))

    // Assert
    await waitFor(() =>
      expect(consoleError).toHaveBeenCalledWith('Failed to download proposal Excel file:', error),
    )
    expect(anchorClick).not.toHaveBeenCalled()
  })

  it('calls onUpload when "Aangepaste Excel uploaden" is clicked', async () => {
    // Arrange
    const onUpload = vi.fn()
    renderPage({ onUpload })

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Aangepaste Excel uploaden' }))

    // Assert
    expect(onUpload).toHaveBeenCalledTimes(1)
  })

  it('calls onApprove when "Goedkeuren" is clicked', async () => {
    // Arrange
    const onApprove = vi.fn()
    renderPage({ onApprove })

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Goedkeuren' }))

    // Assert
    expect(onApprove).toHaveBeenCalledTimes(1)
  })

  describe('approve dialog (IT2627T06-185)', () => {
    beforeEach(() => {
      vi.mocked(approveProposal).mockReset()
    })

    async function openApproveDialog() {
      await userEvent.click(screen.getByRole('button', { name: 'Goedkeuren' }))
      return screen.getByRole('textbox', { name: 'Omschrijving' })
    }

    it('TC-185-01 opens "Proposal goedkeuren?" with an explanation of the AI review', async () => {
      // Arrange
      renderPage()

      // Act
      await openApproveDialog()

      // Assert
      expect(screen.getByRole('heading', { name: 'Proposal goedkeuren?' })).toBeInTheDocument()
      expect(screen.getByText(/controleert de AI het voorstel/)).toBeInTheDocument()
      expect(approveProposal).not.toHaveBeenCalled()
    })

    it('TC-185-01 prefills "Eerste versie voor <klant>" for version 1', async () => {
      // Arrange
      useProposalStore.setState({ proposal: { ...PROPOSAL, versie: 1 } })
      renderPage()

      // Act
      const description = await openApproveDialog()

      // Assert
      expect(description).toHaveValue('Eerste versie voor brunos')
    })

    it('starts empty for later versions and is optional', async () => {
      // Arrange
      renderPage()

      // Act
      const description = await openApproveDialog()

      // Assert
      expect(description).toHaveValue('')
      expect(screen.getByRole('button', { name: 'Bevestigen' })).toBeEnabled()
    })

    it('can be confirmed when the description is empty', async () => {
      // Arrange
      renderPage()
      const description = await openApproveDialog()

      // Act
      await userEvent.clear(description)

      // Assert
      expect(screen.getByRole('button', { name: 'Bevestigen' })).toBeEnabled()
    })

    it('limits the description to 200 characters', async () => {
      // Arrange
      renderPage()

      // Act
      const description = await openApproveDialog()

      // Assert
      expect(description).toHaveAttribute('maxLength', '200')
    })

    it('TC-185-01 closes without changes when "Annuleren" is clicked', async () => {
      // Arrange
      renderPage()
      await openApproveDialog()

      // Act
      await userEvent.click(screen.getByRole('button', { name: 'Annuleren' }))

      // Assert
      expect(screen.queryByRole('heading', { name: 'Proposal goedkeuren?' })).not.toBeInTheDocument()
      expect(approveProposal).not.toHaveBeenCalled()
    })

    it('approves with the trimmed description and closes the dialog', async () => {
      // Arrange
      vi.mocked(approveProposal).mockResolvedValue(undefined)
      renderPage()
      const description = await openApproveDialog()

      // Act
      await userEvent.type(description, '  Kolom leverdatum aangepast  ')
      await userEvent.click(screen.getByRole('button', { name: 'Bevestigen' }))

      // Assert
      await waitFor(() =>
        expect(approveProposal).toHaveBeenCalledWith('brunos', 'v2', 'inbound', 'Kolom leverdatum aangepast', false),
      )
      await waitFor(() =>
        expect(screen.queryByRole('heading', { name: 'Proposal goedkeuren?' })).not.toBeInTheDocument(),
      )
    })

    it('displays the error banner when approving fails', async () => {
      // Arrange
      const errorMsg = 'De AI-controle is al bezig; dit voorstel kan niet opnieuw goedgekeurd worden'
      vi.mocked(approveProposal).mockRejectedValue(new Error(errorMsg))
      renderPage()
      const description = await openApproveDialog()

      // Act
      await userEvent.type(description, 'Ok')
      await userEvent.click(screen.getByRole('button', { name: 'Bevestigen' }))

      // Assert
      await waitFor(() => expect(screen.getByTestId('approval-error-banner')).toHaveTextContent(errorMsg))
    })

    it('disables "Goedkeuren" while the AI review is running', () => {
      // Arrange
      useProposalStore.setState({ proposal: { ...PROPOSAL, status: 'AI-controle bezig', statusCode: 'AI_CHECKING_REVIEW' } })

      // Act
      renderPage()

      // Assert
      const button = screen.getByRole('button', { name: 'Goedkeuren' })
      expect(button).toBeDisabled()
      expect(button).toHaveAttribute('title', expect.stringContaining('AI-controle is bezig'))
    })

    it('disables "Goedkeuren" when status is not In review', () => {
      // Arrange
      useProposalStore.setState({ proposal: { ...PROPOSAL, status: 'Klaar om na te kijken', statusCode: 'READY_FOR_REVIEW' } })

      // Act
      renderPage()

      // Assert
      const button = screen.getByRole('button', { name: 'Goedkeuren' })
      expect(button).toBeDisabled()
      expect(button).toHaveAttribute('title', "Alleen voorstellen met de status 'In review' kunnen worden goedgekeurd")
    })
  })

  describe('override an AI rejection (IT2627T06-318)', () => {
    const AI_REVIEW = {
      decision: 'REJECTED',
      summary: 'Tegenstrijdige mappings gevonden',
      findings: ['INCOTERMS1 twee keer gemapt', 'Leverdatum ontbreekt'],
    }
    const RETURNED: Proposal = { ...PROPOSAL, status: 'Teruggestuurd', statusCode: 'RETURNED', aiReview: AI_REVIEW }

    beforeEach(() => {
      vi.mocked(approveProposal).mockReset()
      useProposalStore.setState({ proposal: RETURNED, approvalMessage: null, actionError: null })
    })

    const arrow = () => screen.queryByRole('button', { name: 'Meer opties voor goedkeuren' })

    async function openOverrideDialog() {
      await userEvent.click(arrow()!)
      await userEvent.click(screen.getByRole('button', { name: 'Overschrijven' }))
      return screen.getByRole('dialog')
    }

    it('shows the arrow next to "Goedkeuren" for a content rejection', () => {
      // Act
      renderPage()

      // Assert
      expect(arrow()).toBeInTheDocument()
    })

    it.each([
      ['an in-review proposal', { ...PROPOSAL }],
      ['an in-review proposal with an old rejection', { ...PROPOSAL, aiReview: AI_REVIEW }],
      ['a technical error (back in review, no AI decision)', { ...PROPOSAL, statusCode: 'IN_REVIEW', reviewStatus: 'FAILED' as const }],
      ['a returned proposal without aiReview', { ...RETURNED, aiReview: undefined }],
      ['a returned proposal the AI accepted', { ...RETURNED, aiReview: { ...AI_REVIEW, decision: 'ACCEPTED' } }],
    ])('shows no arrow for %s', (_, proposal) => {
      // Arrange
      useProposalStore.setState({ proposal: proposal as Proposal })

      // Act
      renderPage()

      // Assert
      expect(arrow()).not.toBeInTheDocument()
      expect(screen.queryByRole('button', { name: 'Overschrijven' })).not.toBeInTheDocument()
    })

    it('the arrow controls the menu with "Overschrijven" and closes on Escape', async () => {
      // Act
      renderPage()

      // Assert: closed initially
      expect(arrow()).toHaveAttribute('aria-controls', 'approve-menu')
      expect(arrow()).toHaveAttribute('aria-expanded', 'false')
      expect(document.getElementById('approve-menu')).not.toBeInTheDocument()

      // Open menu
      await userEvent.click(arrow()!)
      expect(arrow()).toHaveAttribute('aria-expanded', 'true')
      const menu = document.getElementById('approve-menu')!
      expect(menu).toBeInTheDocument()
      expect(within(menu).getByRole('button', { name: 'Overschrijven' })).toBeInTheDocument()

      // Escape closes the menu
      await userEvent.keyboard('{Escape}')
      expect(arrow()).toHaveAttribute('aria-expanded', 'false')
      expect(document.getElementById('approve-menu')).not.toBeInTheDocument()
    })

    it('opens the dialog in override mode with a red warning', async () => {
      // Arrange
      renderPage()

      // Act
      const dialog = await openOverrideDialog()

      // Assert
      const heading = within(dialog).getByRole('heading', { name: 'Voorstel goedkeuren ondanks de AI-afkeuring?' })
      expect(heading).toHaveClass('text-red')
      expect(within(dialog).getByText('De AI-controle heeft dit voorstel afgekeurd.')).toHaveClass('text-red')
      expect(within(dialog).getByText(/zonder nieuwe\s+AI-controle omgezet/)).toBeInTheDocument()
      expect(within(dialog).getByRole('button', { name: 'Overschrijven' })).toBeEnabled()
      expect(within(dialog).queryByRole('button', { name: 'Bevestigen' })).not.toBeInTheDocument()
      expect(approveProposal).not.toHaveBeenCalled()
    })

    it('redirects immediately to the Proposals page while the override is being processed', async () => {
      // Arrange
      vi.mocked(approveProposal).mockReturnValue(new Promise(() => {}))
      renderPage()
      const dialog = await openOverrideDialog()

      // Act
      await userEvent.click(within(dialog).getByRole('button', { name: 'Overschrijven' }))

      // Assert
      expect(await screen.findByTestId('home-page')).toBeInTheDocument()
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
      expect(approveProposal).toHaveBeenCalledWith('brunos', 'v2', 'inbound', '', true)
    })

    it('"Annuleren" closes the dialog without calling anything', async () => {
      // Arrange
      renderPage()
      const dialog = await openOverrideDialog()

      // Act
      await userEvent.click(within(dialog).getByRole('button', { name: 'Annuleren' }))

      // Assert
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
      expect(approveProposal).not.toHaveBeenCalled()
    })

    it('confirming calls approveProposal with override true and the description', async () => {
      // Arrange
      vi.mocked(approveProposal).mockResolvedValue(undefined)
      renderPage()
      const dialog = await openOverrideDialog()

      // Act
      await userEvent.type(within(dialog).getByRole('textbox', { name: 'Omschrijving' }), '  Rij 3 klopt  ')
      await userEvent.click(within(dialog).getByRole('button', { name: 'Overschrijven' }))

      // Assert
      await waitFor(() =>
        expect(approveProposal).toHaveBeenCalledWith('brunos', 'v2', 'inbound', 'Rij 3 klopt', true),
      )
      expect(approveProposal).toHaveBeenCalledTimes(1)
    })

    it('a normal "Goedkeuren" sends override false, not the click event', async () => {
      // Arrange
      useProposalStore.setState({ proposal: PROPOSAL })
      vi.mocked(approveProposal).mockResolvedValue(undefined)
      renderPage()

      // Act
      await userEvent.click(screen.getByRole('button', { name: 'Goedkeuren' }))
      expect(screen.getByRole('heading', { name: 'Proposal goedkeuren?' })).toBeInTheDocument()
      await userEvent.click(screen.getByRole('button', { name: 'Bevestigen' }))

      // Assert
      await waitFor(() => expect(approveProposal).toHaveBeenCalledTimes(1))
      const args = vi.mocked(approveProposal).mock.calls[0]!
      expect(args[4]).toBe(false)
    })

    it('navigates to Home with "Voorstel goedgekeurd na overschrijving."', async () => {
      // Arrange
      vi.mocked(approveProposal).mockResolvedValue(undefined)
      renderPage()
      const dialog = await openOverrideDialog()

      // Act
      await userEvent.click(within(dialog).getByRole('button', { name: 'Overschrijven' }))

      // Assert
      const banner = await screen.findByTestId('approval-success-banner')
      expect(banner).toHaveTextContent('Voorstel goedgekeurd na overschrijving.')
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    })

    it('navigates to Home with "Overschrijven mislukt." when the override fails', async () => {
      // Arrange
      const detail = 'De AI-controle is geslaagd, maar de omzetting naar een mapping package is mislukt.'
      vi.mocked(approveProposal).mockRejectedValue(new Error(detail))
      renderPage()
      const dialog = await openOverrideDialog()

      // Act
      await userEvent.click(within(dialog).getByRole('button', { name: 'Overschrijven' }))

      // Assert
      const banner = await screen.findByTestId('approval-error-banner')
      expect(banner).toHaveTextContent('Overschrijven mislukt.')
      expect(banner).toHaveTextContent(detail)
    })

    it('keeps the AI findings visible in the red notice, also with the dialog open', async () => {
      // Arrange
      renderPage()
      const notice = screen.getByRole('heading', { name: 'Voorstel afgekeurd door AI-controle' }).closest('[role="alert"]')!

      // Act
      await openOverrideDialog()

      // Assert
      expect(notice).toBeInTheDocument()
      expect(notice).toHaveTextContent('Tegenstrijdige mappings gevonden')
      for (const finding of AI_REVIEW.findings) {
        expect(within(notice as HTMLElement).getByText(finding)).toBeInTheDocument()
      }
    })

    describe('ApproveProposalDialog', () => {
      const props = { customer: 'brunos', version: 2, isSubmitting: false, onCancel: vi.fn(), onConfirm: vi.fn() }

      it('shows "Bevestigen" and no red warning without override', () => {
        // Act
        render(<ApproveProposalDialog {...props} />)

        // Assert
        expect(screen.getByRole('button', { name: 'Bevestigen' })).toHaveClass('btn--primary')
        expect(screen.queryByText('De AI-controle heeft dit voorstel afgekeurd.')).not.toBeInTheDocument()
      })

      it('shows a red "Overschrijven" button in override mode', () => {
        // Act
        render(<ApproveProposalDialog {...props} override />)

        // Assert
        expect(screen.getByRole('button', { name: 'Overschrijven' })).toHaveClass('btn--danger')
      })

      it('shows "Omzetten…" while submitting in override mode', () => {
        // Act
        render(<ApproveProposalDialog {...props} override isSubmitting />)

        // Assert
        expect(screen.getByRole('button', { name: 'Omzetten…' })).toBeDisabled()
        expect(screen.getByRole('textbox', { name: 'Omschrijving' })).toBeDisabled()
      })
    })
  })

  it('calls onDelete when "Verwijderen" is clicked with prop', async () => {
    // Arrange
    const onDelete = vi.fn()
    renderPage({ onDelete })

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Verwijderen' }))

    // Assert
    expect(onDelete).toHaveBeenCalledTimes(1)
  })

  it('opens delete confirmation dialog when "Verwijderen" is clicked', async () => {
    // Arrange
    renderPage()

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Verwijderen' }))

    // Assert
    expect(screen.getByText(/Ben je zeker dat je dit wilt verwijderen/i)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Proceed' })).toBeDisabled()
  })

  it('sends delete request with entered deleteCheck when Proceed is clicked', async () => {
    // Arrange
    vi.mocked(deleteProposal).mockResolvedValue(undefined)
    renderPage()

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Verwijderen' }))
    const input = screen.getByPlaceholderText('brunos')
    await userEvent.type(input, 'brunos')

    const proceedBtn = screen.getByRole('button', { name: 'Proceed' })
    expect(proceedBtn).toBeEnabled()
    await userEvent.click(proceedBtn)

    // Assert
    await waitFor(() => {
      expect(deleteProposal).toHaveBeenCalledWith('brunos', 'v2', 'inbound', 'brunos')
    })
    await waitFor(() => {
      expect(screen.getByTestId('delete-success-banner')).toBeInTheDocument()
    })
    expect(screen.getByText('Voorstel succesvol verwijderd.')).toBeInTheDocument()
    expect(screen.getByText('Voorstel voor brunos (v2) is succesvol verwijderd.')).toBeInTheDocument()
  })

  it('displays error banner when delete fails', async () => {
    // Arrange
    const errorMsg = "Confirmation check failed: deleteCheck ('wrong') must match company name ('brunos')"
    vi.mocked(deleteProposal).mockRejectedValue(new Error(errorMsg))
    renderPage()

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Verwijderen' }))
    const input = screen.getByPlaceholderText('brunos')
    await userEvent.type(input, 'wrong')
    await userEvent.click(screen.getByRole('button', { name: 'Proceed' }))

    // Assert
    await waitFor(() => {
      const alert = screen.getByRole('alert')
      expect(alert).toBeInTheDocument()
      expect(alert).toHaveTextContent(errorMsg)
    })
  })

  it('closes delete dialog when Annuleren is clicked', async () => {
    // Arrange
    renderPage()

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Verwijderen' }))
    expect(screen.getByText(/Ben je zeker dat je dit wilt verwijderen/i)).toBeInTheDocument()

    await userEvent.click(screen.getByRole('button', { name: 'Annuleren' }))

    // Assert
    expect(screen.queryByText(/Ben je zeker dat je dit wilt verwijderen/i)).not.toBeInTheDocument()
  })

  it('shows a dash for an invalid upload date', () => {
    // Arrange
    useProposalStore.setState({ proposal: { ...PROPOSAL, geupload: 'geen datum' } })

    // Act
    renderPage()

    // Assert
    expect(screen.getByText('Geüpload op —')).toBeInTheDocument()
  })

  it('shows nothing when there is no proposal', () => {
    // Arrange
    useProposalStore.setState({ proposal: null })

    // Act
    renderPage()

    // Assert
    expect(screen.queryByRole('main')).not.toBeInTheDocument()
  })

  it('does not fetch anything without a company in the url', () => {
    // Act
    renderPage({}, '/proposals')

    // Assert
    expect(useProposalStore.getState().fetchProposal).not.toHaveBeenCalled()
  })

  it('links back to the home page', () => {
    // Act
    renderPage()

    // Assert
    expect(screen.getByRole('link', { name: 'Proposals' })).toHaveAttribute('href', '/')
  })
})
