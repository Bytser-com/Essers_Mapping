import React from 'react'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Routes, Route } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import ProposalPage from '../../pages/ProposalPage'
import Home from '../../pages/Home'
import { useProposalStore } from '../../stores/proposalStore'

const PROPOSAL = {
  klant: 'brunos',
  versie: 1,
  proposalType: 'inbound',
  status: 'In review',
  statusCode: 'IN_REVIEW',
  geupload: '2026-10-30T10:00:00',
  mappings: [{ id: 'MP-001', bronveld: 'Klant/Nummer', doelveld: 'Klantnummer', zekerheid: 92, opmerking: '' }],
}

function renderPage() {
  render(
    <MemoryRouter initialEntries={['/proposals/brunos']}>
      <Routes>
        <Route path="/proposals/:company" element={<ProposalPage />} />
        <Route path="/" element={<Home />} />
      </Routes>
    </MemoryRouter>
  )
}

describe('ProposalPage integration', () => {
  beforeEach(() => {
    useProposalStore.setState({ proposal: null, loading: false, error: null, deleteSuccessMessage: null })
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('shows the proposal returned by the API', async () => {
    // Arrange
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, json: async () => PROPOSAL }))

    // Act
    renderPage()

    // Assert
    expect(await screen.findByText('brunos · v1 · inbound')).toBeInTheDocument()
    expect(fetch).toHaveBeenCalledWith(expect.stringContaining('/proposals?company=brunos'))
  })

  it('shows the error when the API returns 404', async () => {
    // Arrange
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 404 }))

    // Act
    renderPage()

    // Assert
    expect(await screen.findByText('geen mapping gevonden (status 404)')).toBeInTheDocument()
    expect(fetch).toHaveBeenCalledWith(expect.stringContaining('/proposals?company=brunos'))
  })

  it('shows the error when the API returns 503', async () => {
    // Arrange
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 503 }))

    // Act
    renderPage()

    // Assert
    expect(await screen.findByText('De bestanden zijn tijdelijk niet bereikbaar (status 503)')).toBeInTheDocument()
    expect(fetch).toHaveBeenCalledWith(expect.stringContaining('/proposals?company=brunos'))
  })

  it('sends the approval to the converter and shows a 409 as an alert banner', async () => {
    // Arrange
    const detail = 'De AI-controle is al bezig; dit voorstel kan niet opnieuw goedgekeurd worden'
    const fetchMock = vi.fn().mockImplementation((url, options) => {
      if (options?.method === 'POST') {
        return Promise.resolve({ ok: false, status: 409, json: async () => ({ detail }) })
      }
      return Promise.resolve({ ok: true, status: 200, json: async () => PROPOSAL })
    })
    vi.stubGlobal('fetch', fetchMock)

    // Act
    renderPage()
    expect(await screen.findByText('brunos · v1 · inbound')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Goedkeuren' }))
    await userEvent.click(screen.getByRole('button', { name: 'Bevestigen' }))

    // Assert
    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent(detail))
    expect(fetchMock).toHaveBeenCalledWith(
      expect.stringContaining('/api/converter/approve?company=brunos&version=v1&proposalType=inbound'),
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ description: 'Eerste versie voor brunos', override: false }),
      }
    )
  })

  describe('override an AI rejection (IT2627T06-318)', () => {
    const RETURNED = {
      ...PROPOSAL,
      status: 'Teruggestuurd',
      statusCode: 'RETURNED',
      aiReview: { decision: 'REJECTED', summary: 'Tegenstrijdige mappings gevonden', findings: ['INCOTERMS1 twee keer gemapt'] },
    }

    beforeEach(() => {
      useProposalStore.setState({ approvalMessage: null, actionError: null })
    })

    function mockBackend(approveResponse) {
      const fetchMock = vi.fn().mockImplementation((url, options) => {
        if (options?.method === 'POST') {
          return Promise.resolve(approveResponse)
        }
        return Promise.resolve({ ok: true, status: 200, json: async () => RETURNED })
      })
      vi.stubGlobal('fetch', fetchMock)
      return fetchMock
    }

    async function override() {
      renderPage()
      expect(await screen.findByText('brunos · v1 · inbound')).toBeInTheDocument()
      await userEvent.click(screen.getByRole('button', { name: 'Meer opties voor goedkeuren' }))
      await userEvent.click(screen.getByRole('button', { name: 'Overschrijven' }))
      await userEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Overschrijven' }))
    }

    it('POSTs { description, override: true } to /api/converter/approve', async () => {
      // Arrange
      const fetchMock = mockBackend({ ok: true, status: 200, json: async () => ({ status: 'ACCEPTED', overridden: true }) })

      // Act
      await override()

      // Assert
      await waitFor(() =>
        expect(fetchMock).toHaveBeenCalledWith(
          expect.stringContaining('/api/converter/approve?company=brunos&version=v1&proposalType=inbound'),
          {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ description: 'Eerste versie voor brunos', override: true }),
          }
        )
      )
      expect(fetchMock.mock.calls.filter(([, options]) => options?.method === 'POST')).toHaveLength(1)
      expect(await screen.findByTestId('approval-success-banner')).toHaveTextContent('Voorstel goedgekeurd na overschrijving.')
    })

    it.each([
      [409, 'Alleen een voorstel dat door de AI-controle is afgekeurd, kan overschreven worden'],
      [502, "De AI-controle is geslaagd, maar de omzetting naar een mapping package is mislukt. Het voorstel staat terug op 'In review'."],
    ])('shows the error message of a %i', async (status, detail) => {
      // Arrange
      mockBackend({ ok: false, status, json: async () => ({ detail }) })

      // Act
      await override()

      // Assert
      const banner = await screen.findByTestId('approval-error-banner')
      expect(banner).toHaveAttribute('role', 'alert')
      expect(banner).toHaveTextContent('Overschrijven mislukt.')
      expect(banner).toHaveTextContent(detail)
    })
  })

  it('deletes proposal and navigates home when confirming delete with matching company name', async () => {
    // Arrange
    const fetchMock = vi.fn().mockImplementation((url, options) => {
      if (options?.method === 'DELETE') {
        return Promise.resolve({
          ok: true,
          status: 204,
        })
      }
      return Promise.resolve({
        ok: true,
        status: 200,
        json: async () => PROPOSAL,
      })
    })
    vi.stubGlobal('fetch', fetchMock)

    // Act
    renderPage()
    expect(await screen.findByText('brunos · v1 · inbound')).toBeInTheDocument()

    // Click delete button to open modal
    await userEvent.click(screen.getByRole('button', { name: 'Verwijderen' }))
    expect(screen.getByText(/Ben je zeker dat je dit wilt verwijderen/i)).toBeInTheDocument()

    // Type company name in input
    const input = screen.getByPlaceholderText('brunos')
    await userEvent.type(input, 'brunos')

    // Click proceed
    await userEvent.click(screen.getByRole('button', { name: 'Proceed' }))

    // Assert
    await waitFor(() => {
      expect(fetchMock).toHaveBeenCalledWith(
        expect.stringContaining('/proposals?company=brunos&version=v1&proposalType=inbound'),
        {
          method: 'DELETE',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ deleteCheck: 'brunos' }),
        }
      )
    })

    // Assert redirection to Home and delete success banner displayed
    await waitFor(() => {
      expect(screen.getByTestId('delete-success-banner')).toBeInTheDocument()
    })
    expect(screen.getByText('Voorstel succesvol verwijderd.')).toBeInTheDocument()
    expect(screen.getByText('Voorstel voor brunos (v1) is succesvol verwijderd.')).toBeInTheDocument()
  })

  it('displays the 400 error alert banner when deleteCheck does not match', async () => {
    // Arrange
    const problemDetail = {
      title: 'Invalid Request Parameter',
      status: 400,
      detail: "Confirmation check failed: deleteCheck ('wrong') must match company name ('brunos')",
    }

    const fetchMock = vi.fn().mockImplementation((url, options) => {
      if (options?.method === 'DELETE') {
        return Promise.resolve({
          ok: false,
          status: 400,
          json: async () => problemDetail,
        })
      }
      return Promise.resolve({
        ok: true,
        status: 200,
        json: async () => PROPOSAL,
      })
    })
    vi.stubGlobal('fetch', fetchMock)

    // Act
    renderPage()
    expect(await screen.findByText('brunos · v1 · inbound')).toBeInTheDocument()

    // Click delete button to open modal
    await userEvent.click(screen.getByRole('button', { name: 'Verwijderen' }))
    const input = screen.getByPlaceholderText('brunos')
    await userEvent.type(input, 'wrong')

    await userEvent.click(screen.getByRole('button', { name: 'Proceed' }))

    // Assert
    await waitFor(() => {
      const alert = screen.getByRole('alert')
      expect(alert).toBeInTheDocument()
      expect(alert).toHaveTextContent(
        "Confirmation check failed: deleteCheck ('wrong') must match company name ('brunos')"
      )
    })
  })
})