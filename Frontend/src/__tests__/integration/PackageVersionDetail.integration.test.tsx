// One version of a mapping package – integration test: the PackageVersionDetail page, the
// mapping package store and the real API service together. Only the network (fetch) is replaced
// by a fake backend that answers like the Version_Control API (GET /packages/versions/changes).
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import PackageVersionDetail from '../../pages/PackageVersionDetail'
import type { PackageVersionDetail as VersionDetail } from '../../services/mappingPackageOverviewService'
import { useMappingPackageStore } from '../../stores/mappingPackageStore'

// createdAt without timezone: shown as is, whatever the timezone of the test machine
const v3: VersionDetail = {
  version: 'v3',
  isActive: true,
  createdAt: '2026-11-12T10:00:00',
  createdBy: 'analist_a',
  description: '1 mapping gewijzigd',
  previousVersion: 'v2',
  changes: [{ mapping: 'Order/Klant/Naam', oldValue: '/order/customer/name', newValue: '/order/client/name' }],
}

const v1: VersionDetail = {
  ...v3,
  version: 'v1',
  isActive: false,
  description: 'Eerste versie',
  previousVersion: null,
  changes: [{ mapping: 'Order/Klant/Naam', oldValue: null, newValue: '/order/customer/name' }],
}

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
}

// Fake backend: GET /api/version-control/packages/versions/changes returns the version with its changes.
function fakeBackend(detail: VersionDetail) {
  const fetchMock = vi.fn(async (url: string) => {
    if (url.includes('/packages/versions/changes')) return json(detail)
    return json({ detail: 'not found' }, 404)
  })
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

function renderPage(path = '/package-versions/brevalis/inbound/v3') {
  render(
    <MemoryRouter initialEntries={[path]}>
      <Routes>
        <Route path="/package-versions/:company/:packageType/:version" element={<PackageVersionDetail />} />
      </Routes>
    </MemoryRouter>,
  )
}

// A path wraps after every "/" thanks to an invisible zero-width space (U+200B): leave it out to compare the text
function plain(text: string | null | undefined) {
  return (text ?? '').replaceAll('​', '')
}

function cellTexts() {
  return screen
    .getAllByRole('row')
    .slice(1)
    .map((tr) => within(tr).getAllByRole('cell').map((td) => plain(td.textContent)))
}

beforeEach(() => {
  // Every test starts with an empty store: the version of the previous test must not stay behind
  useMappingPackageStore.setState({ versionDetail: null, versionDetailLoading: false, versionDetailError: null })
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('Version Control – one version of a mapping package', () => {
  it('the page asks the API for the company, type and version from the URL', async () => {
    const fetchMock = fakeBackend(v3)
    renderPage()

    await screen.findByRole('table')
    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/version-control/packages/versions/changes?company=brevalis&packageType=inbound&version=v3',
      expect.anything(),
    )
  })

  it('shows the version, approval, description and changes from the backend', async () => {
    fakeBackend(v3)
    renderPage()

    expect(await screen.findByText('Goedgekeurd door analist_a op 12/11/2026 om 10:00')).toBeInTheDocument()
    expect(screen.getByRole('heading', { level: 1, name: 'Versie 3' })).toBeInTheDocument()
    expect(screen.getByText('Actief')).toBeInTheDocument()
    expect(screen.getByText('1 mapping gewijzigd')).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Wijzigingen tegenover versie 2' })).toBeInTheDocument()
    expect(cellTexts()).toEqual([['Order/Klant/Naam', '/order/customer/name', '/order/client/name']])
  })

  it('highlights the difference between the old and the new value from the backend', async () => {
    fakeBackend(v3)
    renderPage()

    await screen.findByRole('table')
    const [, oldCell, newCell] = within(screen.getAllByRole('row')[1]!).getAllByRole('cell')
    const oldMark = oldCell!.querySelector('mark')
    const newMark = newCell!.querySelector('mark')
    expect(oldMark?.tagName).toBe('MARK')
    expect(newMark?.tagName).toBe('MARK')
    expect(plain(oldMark?.textContent)).toBe('ustomer')
    expect(plain(newMark?.textContent)).toBe('lient')
  })

  it('the first version from the backend shows the message and the complete mapping', async () => {
    fakeBackend(v1)
    renderPage('/package-versions/brevalis/inbound/v1')

    expect(await screen.findByText('Eerste versie, er is geen vorige versie om mee te vergelijken')).toBeInTheDocument()
    expect(cellTexts()).toEqual([['Order/Klant/Naam', '—', '/order/customer/name']])
  })

  it('shows "Geen wijzigingen tegenover versie 2" when the backend sends no changes', async () => {
    fakeBackend({ ...v3, changes: [] })
    renderPage()

    expect(await screen.findByText('Geen wijzigingen tegenover versie 2')).toBeInTheDocument()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
  })

  it('shows a loading message while the version is being loaded', async () => {
    let answer: (response: Response) => void = () => { }
    vi.stubGlobal('fetch', vi.fn(() => new Promise<Response>((resolve) => { answer = resolve })))
    renderPage()

    expect(await screen.findByText('Versie laden…')).toBeInTheDocument()

    answer(json(v3))
    expect(await screen.findByRole('table')).toBeInTheDocument()
    expect(screen.queryByText('Versie laden…')).not.toBeInTheDocument()
  })

  it('the page shows the error message when the backend answers with an error (HTTP 502)', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json({ title: 'SFTP Storage Error' }, 502)))
    renderPage()

    expect(await screen.findByRole('alert')).toHaveTextContent('De versie kon niet geladen worden.')
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
  })

  it('the page shows the error message when the backend cannot be reached', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')))
    renderPage()

    expect(await screen.findByRole('alert')).toHaveTextContent('De versie kon niet geladen worden.')
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
  })

  it('"Opnieuw proberen" loads the version again and shows it', async () => {
    const fetchMock = vi
      .fn()
      .mockRejectedValueOnce(new TypeError('Failed to fetch'))
      .mockResolvedValueOnce(json(v3))
    vi.stubGlobal('fetch', fetchMock)
    renderPage()

    await userEvent.click(await screen.findByRole('button', { name: 'Opnieuw proberen' }))

    expect(await screen.findByRole('table')).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })

  it('special characters in the company name are encoded in the API request and in the breadcrumb', async () => {
    const fetchMock = fakeBackend(v3)
    renderPage('/package-versions/Brevalis%20%26%20Co%2FBE/inbound/v3')

    await screen.findByRole('table')
    const params = new URL(fetchMock.mock.calls[0]![0], 'http://localhost').searchParams
    expect(params.get('company')).toBe('Brevalis & Co/BE')
    expect(params.get('packageType')).toBe('inbound')
    expect(params.get('version')).toBe('v3')
    expect(fetchMock.mock.calls[0]![0]).toContain('company=Brevalis+%26+Co%2FBE&')
    expect(screen.getByRole('link', { name: 'Brevalis & Co/BE' })).toHaveAttribute(
      'href',
      '/package-versions/Brevalis%20%26%20Co%2FBE/inbound',
    )
  })
})
