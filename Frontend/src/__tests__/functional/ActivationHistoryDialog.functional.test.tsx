import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import PackageVersions from '../../pages/PackageVersions'
import { useMappingPackageStore } from '../../stores/mappingPackageStore'

const fetchMock = vi.fn()

function jsonResponse(body: unknown, ok = true, status = 200) {
  return Promise.resolve({
    ok,
    status,
    json: () => Promise.resolve(body),
  })
}

function renderPage() {
  return render(
    <MemoryRouter initialEntries={['/package-versions/nouryon/inbound']}>
      <Routes>
        <Route path="/package-versions/:company/:packageType" element={<PackageVersions />} />
      </Routes>
    </MemoryRouter>,
  )
}

describe('PackageVersions activation history button and dialog', () => {
  beforeEach(() => {
    useMappingPackageStore.setState({
      packages: null,
      loading: false,
      error: null,
      versions: null,
      versionsLoading: false,
      versionsError: null,
    })
    fetchMock.mockReset()
    vi.stubGlobal('fetch', fetchMock)
  })

  it('shows last activation summary on the button without fetching history until clicked', async () => {
    fetchMock.mockImplementation((url: string) => {
      if (url.includes('/packages/versions')) {
        return jsonResponse([
          {
            version: 'v2',
            isActive: true,
            createdAt: '2026-10-02T09:15:00Z',
            createdBy: 'analist_b',
            description: 'Second version',
            activatedAt: '2026-10-03T11:30:00Z',
            activatedBy: 'Robbe',
          },
          {
            version: 'v1',
            isActive: false,
            createdAt: '2026-09-29T09:30:00Z',
            createdBy: 'analist_a',
            description: 'First version',
            activatedAt: null,
            activatedBy: null,
          },
        ])
      }
      if (url.includes('/packages/active/history')) {
        return jsonResponse([
          {
            version: 'v2',
            previous_version: 'v1',
            activated_at: '2026-10-03T11:30:00Z',
            activated_by: 'Robbe',
          },
          {
            version: 'v1',
            previous_version: null,
            activated_at: '2026-09-29T10:00:00Z',
            activated_by: 'analist_a',
          },
        ])
      }
      return jsonResponse([], false, 404)
    })

    renderPage()

    const historyBtn = await screen.findByRole('button', { name: /Activatiegeschiedenis/i })
    expect(historyBtn).toHaveTextContent('Laatst: v2 door Robbe')
    // active-history.json endpoint must NOT be called before clicking the button
    expect(fetchMock).toHaveBeenCalledTimes(1)

    await userEvent.click(historyBtn)

    const dialog = await screen.findByRole('dialog')
    expect(within(dialog).getByText('Activatiegeschiedenis — nouryon (inbound)')).toBeInTheDocument()
    expect(await within(dialog).findByText('Robbe')).toBeInTheDocument()
    expect(within(dialog).getByText('analist_a')).toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledTimes(2)

    await userEvent.click(within(dialog).getByRole('button', { name: 'Sluiten' }))
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })
})
