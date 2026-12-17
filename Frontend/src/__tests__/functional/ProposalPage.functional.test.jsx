import React from 'react'
import { fireEvent, render, screen, within } from '@testing-library/react'
import { MemoryRouter, Routes, Route } from 'react-router-dom'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import ProposalPage from '../../pages/ProposalPage'
import { useProposalStore } from '../../stores/proposalStore'
import { POLL_INTERVAL_MS } from '../../services/proposalOverviewService'

const MAPPING = { id: 'MP-001', bronveld: 'Klant/Nummer', doelveld: 'Klantnummer', zekerheid: 92, opmerking: '' }
const SECOND_MAPPING = { id: 'MP-002', bronveld: 'Klant/Naam', doelveld: 'Naam', zekerheid: 64, opmerking: '' }
const REVIEW_MAPPING = { id: 'MP-003', bronveld: null, doelveld: 'Leverdatum', zekerheid: null, opmerking: '' }

const PROPOSAL = {
    klant: 'brunos',
    versie: 1,
    proposalType: 'inbound',
    status: 'Klaar om na te kijken',
    geupload: '2026-10-30T10:00:00',
    mappings: [MAPPING],
}

function renderPage() {
    render(
        <MemoryRouter initialEntries={['/proposals/brunos']}>
            <Routes>
                <Route path="/proposals/:company" element={<ProposalPage />} />
            </Routes>
        </MemoryRouter>
    )
}

describe('ProposalPage', () => {
    beforeEach(() => {
        useProposalStore.setState({ proposal: null, loading: false, error: null, fetchProposal: vi.fn(), refreshProposal: vi.fn() })
    })

    it('shows the company, version and upload date', () => {
        // Arrange
        useProposalStore.setState({ proposal: PROPOSAL })

        // Act
        renderPage()

        // Assert
        expect(screen.getByText('brunos · v1 · inbound')).toBeInTheDocument()
        expect(screen.getByText('Geüpload op 30/10/2026 om 10:00')).toBeInTheDocument()
    })

    it('shows a row per mapping', () => {
        // Arrange
        useProposalStore.setState({ proposal: { ...PROPOSAL, mappings: [MAPPING, SECOND_MAPPING] } })

        // Act
        renderPage()

        // Assert
        expect(screen.getByText('Klant/Nummer')).toBeInTheDocument()
        expect(screen.getByText('Klant/Naam')).toBeInTheDocument()
        expect(screen.getByText('Klantnummer')).toBeInTheDocument()
        expect(screen.getByText('Naam')).toBeInTheDocument()
        expect(screen.getByText('92%')).toBeInTheDocument()
        expect(screen.getByText('64%')).toBeInTheDocument()
    })

    it('shows REVIEW_REQUIRED for a mapping without source', () => {
        // Arrange
        useProposalStore.setState({ proposal: { ...PROPOSAL, mappings: [REVIEW_MAPPING] } })

        // Act
        renderPage()

        // Assert
        expect(screen.getByText('REVIEW_REQUIRED')).toBeInTheDocument()
    })

    it('shows no confidence for a mapping without source', () => {
        // Arrange
        useProposalStore.setState({ proposal: { ...PROPOSAL, mappings: [REVIEW_MAPPING] } })

        // Act
        renderPage()

        // Assert
        expect(screen.queryByText(/%/)).not.toBeInTheDocument()
    })

    it('shows the notice when a field needs review', () => {
        // Arrange
        useProposalStore.setState({ proposal: { ...PROPOSAL, mappings: [REVIEW_MAPPING] } })

        // Act
        renderPage()

        // Assert
        expect(screen.getByText(/kon de AI niet invullen/)).toBeInTheDocument()
    })

    it('hides the notice when all fields are filled', () => {
        // Arrange
        useProposalStore.setState({ proposal: { ...PROPOSAL, mappings: [MAPPING] } })

        // Act
        renderPage()

        // Assert
        expect(screen.queryByText(/kon de AI niet invullen/)).not.toBeInTheDocument()
    })

    it('disables approving when status is not In review', () => {
        // Arrange
        useProposalStore.setState({ proposal: PROPOSAL })

        // Act
        renderPage()

        // Assert
        const button = screen.getByRole('button', { name: 'Goedkeuren' })
        expect(button).toBeDisabled()
        expect(button).toHaveAttribute('title', "Alleen voorstellen met de status 'In review' kunnen worden goedgekeurd")
    })

    it('enables approving when the proposal is In review', () => {
        // Arrange
        useProposalStore.setState({ proposal: { ...PROPOSAL, status: 'In review', statusCode: 'IN_REVIEW', mappings: [REVIEW_MAPPING] } })

        // Act
        renderPage()

        // Assert
        expect(screen.getByRole('button', { name: 'Goedkeuren' })).toBeEnabled()
    })

    it('shows the ready label', () => {
        // Arrange
        useProposalStore.setState({ proposal: PROPOSAL })

        // Act
        renderPage()

        // Assert
        expect(screen.getByText('Klaar om na te kijken')).toHaveClass('status--ready')
    })

    it('shows the in-review label', () => {
        // Arrange
        useProposalStore.setState({ proposal: { ...PROPOSAL, status: 'In review' } })

        // Act
        renderPage()

        // Assert
        expect(screen.getByText('In review')).toHaveClass('status--review')
    })

    it('shows the loading text', () => {
        // Arrange
        useProposalStore.setState({ loading: true })

        // Act
        renderPage()

        // Assert
        expect(screen.getByText('Voorstel wordt geladen...')).toBeInTheDocument()
    })

    it('shows the error', () => {
        // Arrange
        useProposalStore.setState({ error: 'Testfout' })

        // Act
        renderPage()

        // Assert
        expect(screen.getByText('Testfout')).toBeInTheDocument()
    })

    it('fetches the proposal of the company in the url', () => {
        // Act
        renderPage()

        // Assert
        expect(useProposalStore.getState().fetchProposal).toHaveBeenCalledWith('brunos')
    })

    it('shows the rejection banner above the fields when proposal status is RETURNED', () => {
        useProposalStore.setState({
            proposal: {
                klant: 'Klant A',
                versie: 1,
                status: 'Teruggestuurd',
                statusCode: 'RETURNED',
                geupload: '2026-03-24T00:00:00Z',
                mappings: [],
                aiReview: {
                    decision: 'REJECTED',
                    summary: 'Conflict found in target fields',
                    findings: [
                        'Target field /Order/Id has multiple conflicting source paths',
                        'Rule DIRECT is missing source path on row 3'
                    ]
                }
            }
        })

        renderPage()

        expect(screen.getByText('Voorstel afgekeurd door AI-controle')).toBeInTheDocument()
        expect(screen.getByText('Conflict found in target fields')).toBeInTheDocument()
        expect(screen.getByText('Target field /Order/Id has multiple conflicting source paths')).toBeInTheDocument()
        expect(screen.getByText('Rule DIRECT is missing source path on row 3')).toBeInTheDocument()
    })
    describe('REVIEW card (story IT2627T06-63)', () => {
        const reviewCard = () => within(screen.getByLabelText('Review'))

        it('TC-63-01 shows "Niet uitgevoerd" twice for a proposal that was not submitted', () => {
            // Arrange
            useProposalStore.setState({ proposal: PROPOSAL })

            // Act
            renderPage()

            // Assert
            expect(reviewCard().getByText('AI-controle:', { exact: false })).toHaveTextContent('AI-controle: Niet uitgevoerd')
            expect(reviewCard().getByText('Omzetting:', { exact: false })).toHaveTextContent('Omzetting: Niet uitgevoerd')
        })

        it('TC-63-02 shows the review running and the conversion not run yet', () => {
            // Arrange
            useProposalStore.setState({ proposal: { ...PROPOSAL, reviewStatus: 'RUNNING', conversionStatus: 'NOT_RUN' } })

            // Act
            renderPage()

            // Assert
            expect(reviewCard().getByText('AI-controle:', { exact: false })).toHaveTextContent('AI-controle: Bezig')
            expect(reviewCard().getByText('Omzetting:', { exact: false })).toHaveTextContent('Omzetting: Niet uitgevoerd')
        })

        it('TC-63-03 shows a rejected review as "Mislukt" in red', () => {
            // Arrange
            useProposalStore.setState({ proposal: { ...PROPOSAL, reviewStatus: 'FAILED', conversionStatus: 'NOT_RUN' } })

            // Act
            renderPage()

            // Assert
            expect(reviewCard().getByText('Mislukt')).toHaveClass('text-red')
            expect(reviewCard().getByText('Omzetting:', { exact: false })).toHaveTextContent('Omzetting: Niet uitgevoerd')
        })

        it('TC-63-04 shows a failed conversion after a successful review', () => {
            // Arrange
            useProposalStore.setState({ proposal: { ...PROPOSAL, reviewStatus: 'SUCCEEDED', conversionStatus: 'FAILED' } })

            // Act
            renderPage()

            // Assert
            expect(reviewCard().getByText('AI-controle:', { exact: false })).toHaveTextContent('AI-controle: Geslaagd')
            expect(reviewCard().getByText('Omzetting:', { exact: false })).toHaveTextContent('Omzetting: Mislukt')
            expect(reviewCard().getByText('Mislukt')).toHaveClass('text-red')
        })

        it('refreshes the proposal by itself while a step is running', () => {
            // Arrange
            vi.useFakeTimers()
            useProposalStore.setState({ proposal: { ...PROPOSAL, reviewStatus: 'SUCCEEDED', conversionStatus: 'RUNNING' } })

            // Act
            renderPage()
            vi.advanceTimersByTime(POLL_INTERVAL_MS)
            vi.useRealTimers()

            // Assert
            expect(useProposalStore.getState().refreshProposal).toHaveBeenCalledWith('brunos')
        })

        it('does not refresh when no step is running', () => {
            // Arrange
            vi.useFakeTimers()
            useProposalStore.setState({ proposal: { ...PROPOSAL, reviewStatus: 'SUCCEEDED', conversionStatus: 'FAILED' } })

            // Act
            renderPage()
            vi.advanceTimersByTime(POLL_INTERVAL_MS * 2)
            vi.useRealTimers()

            // Assert
            expect(useProposalStore.getState().refreshProposal).not.toHaveBeenCalled()
        })
    })
})

describe('ProposalPage upload dialog (TC-43-02)', () => {
    beforeEach(() => {
        useProposalStore.setState({ proposal: PROPOSAL, loading: false, error: null, fetchProposal: vi.fn(), refreshProposal: vi.fn() })
    })

    function openUploadDialog() {
        renderPage()
        fireEvent.click(screen.getByRole('button', { name: 'Aangepaste Excel uploaden' }))
        return screen.getByRole('dialog', { name: 'Aangepaste Excel uploaden' })
    }

    function makeValidXlsxFile(name = 'MProposal-brunos_V1.XLSX') {
        const entry = new TextEncoder().encode('xl/workbook.xml')
        const buf = new Uint8Array(30 + entry.length)
        buf.set([0x50, 0x4b, 0x03, 0x04], 0)
        buf[26] = entry.length & 0xff
        buf[27] = (entry.length >> 8) & 0xff
        buf.set(entry, 30)
        return new File([buf], name)
    }

    it('refuses a dropped PDF with a clear message and keeps Uploaden disabled', async () => {
        // Arrange
        const dialog = openUploadDialog()
        const pdf = new File(['%PDF-1.4'], 'document.pdf', { type: 'application/pdf' })

        // Act
        fireEvent.drop(within(dialog).getByText('Sleep een Excel-bestand hierheen'), { dataTransfer: { files: [pdf] } })

        // Assert
        expect(await within(dialog).findByRole('alert')).toHaveTextContent('Upload mislukt: alleen Excel-bestanden (.xlsx) worden aanvaard')
        expect(within(dialog).getByRole('button', { name: 'Uploaden' })).toBeDisabled()
    })

    it('refuses an XML file chosen with Bestanden kiezen', async () => {
        // Arrange
        const dialog = openUploadDialog()
        const xml = new File(['<order/>'], 'order.xml', { type: 'text/xml' })

        // Act
        fireEvent.change(dialog.querySelector('input[type="file"]'), { target: { files: [xml] } })

        // Assert
        expect(await within(dialog).findByRole('alert')).toHaveTextContent('alleen Excel-bestanden (.xlsx)')
        expect(within(dialog).getByRole('button', { name: 'Uploaden' })).toBeDisabled()
    })

    it('accepts a dropped .xlsx file after a refused file', async () => {
        // Arrange
        const dialog = openUploadDialog()
        const dropZone = within(dialog).getByText('Sleep een Excel-bestand hierheen')
        fireEvent.drop(dropZone, { dataTransfer: { files: [new File(['x'], 'document.pdf')] } })
        await within(dialog).findByRole('alert')
        const excel = makeValidXlsxFile('MProposal-brunos_V1.XLSX')

        // Act
        fireEvent.drop(dropZone, { dataTransfer: { files: [excel] } })

        // Assert
        expect(await within(dialog).findByText('MProposal-brunos_V1.XLSX')).toBeInTheDocument()
        expect(within(dialog).queryByRole('alert')).not.toBeInTheDocument()
        expect(within(dialog).getByRole('button', { name: 'Uploaden' })).toBeEnabled()
    })
})
