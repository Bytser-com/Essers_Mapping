// One version of a mapping package – functional tests for src/pages/PackageVersionDetail.tsx (user story 62):
// title, breadcrumb, approval, description, the changes compared to the previous version with the
// differences highlighted, no changes, first version, loading, error + retry.
// The backend is replaced by a mock of fetchVersionChanges; the version lives in stores/mappingPackageStore.ts.
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import PackageVersionDetail from '../../pages/PackageVersionDetail'
import { fetchVersionChanges, type PackageVersionDetail as VersionDetail } from '../../services/mappingPackageOverviewService'
import { useMappingPackageStore } from '../../stores/mappingPackageStore'

// Keep the real types and helpers but replace the API call
vi.mock('../../services/mappingPackageOverviewService', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../services/mappingPackageOverviewService')>()),
  fetchVersionChanges: vi.fn(),
}))

const fetchMock = vi.mocked(fetchVersionChanges)

// createdAt without timezone: shown as is, whatever the timezone of the test machine
const v3: VersionDetail = {
  version: 'v3',
  isActive: false,
  createdAt: '2026-11-12T10:00:00',
  createdBy: 'Analist A',
  description: '2 mappings gewijzigd, 1 toegevoegd en 1 verwijderd',
  previousVersion: 'v2',
  changes: [
    { mapping: 'Order/Klant/Naam', oldValue: '/order/customer/name', newValue: '/order/client/name' },
    { mapping: 'Order/Referentie', oldValue: null, newValue: '/order/reference' },
    { mapping: 'Order/Opmerking', oldValue: '/order/remark', newValue: null },
  ],
}

// The first version has nothing to compare with: every mapping is new
const v1: VersionDetail = {
  ...v3,
  version: 'v1',
  description: 'Eerste versie',
  previousVersion: null,
  changes: [
    { mapping: 'Order/Klant/Naam', oldValue: null, newValue: '/order/customer/name' },
    { mapping: 'Order/Opmerking', oldValue: null, newValue: '/order/remark' },
  ],
}

function renderPage(path = '/package-versions/brevalis/inbound/v3') {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Routes>
        <Route path="/package-versions/:company/:packageType/:version" element={<PackageVersionDetail />} />
        <Route path="/package-versions/:company/:packageType" element={<p>Versiegeschiedenis</p>} />
        <Route path="/version-control" element={<p>Overzicht</p>} />
      </Routes>
    </MemoryRouter>,
  )
}

// The fake backend answers with the given versions in order; the last one keeps repeating.
function answers(...responses: Array<VersionDetail | Error>) {
  let call = 0
  fetchMock.mockImplementation(async () => {
    const response = responses[Math.min(call, responses.length - 1)]!
    call += 1
    if (response instanceof Error) throw response
    return { ...response, changes: [...response.changes] }
  })
}

// A path wraps after every "/" thanks to an invisible zero-width space (U+200B): leave it out to compare the text
function plain(text: string | null | undefined) {
  return (text ?? '').replaceAll('​', '')
}

// The data rows of the table, without the header row
function bodyRows() {
  return screen.getAllByRole('row').slice(1)
}

// The cells (mapping, old value, new value) of the row of a mapping
function cellsOf(mapping: string) {
  const row = bodyRows().find((tr) => plain(within(tr).getAllByRole('cell')[0]!.textContent) === mapping)
  return within(row!).getAllByRole('cell')
}

// The highlighted parts of a cell
function marks(cell: HTMLElement) {
  return Array.from(cell.querySelectorAll('mark'))
}

describe('PackageVersionDetail', () => {
  beforeEach(() => {
    fetchMock.mockReset()
    // Every test starts with an empty store
    useMappingPackageStore.setState({ versionDetail: null, versionDetailLoading: false, versionDetailError: null })
  })

  it('shows the version number as title', () => {
    fetchMock.mockImplementation(() => new Promise<VersionDetail>(() => { }))
    renderPage()

    expect(screen.getByRole('heading', { level: 1, name: 'Versie 3' })).toBeInTheDocument()
  })

  it('shows the breadcrumb "Version Control / company / version" with links to the overview and the history', () => {
    fetchMock.mockImplementation(() => new Promise<VersionDetail>(() => { }))
    renderPage()

    const nav = screen.getByRole('navigation')
    expect(within(nav).getByRole('link', { name: 'Version Control' })).toHaveAttribute('href', '/version-control')
    expect(within(nav).getByRole('link', { name: 'brevalis' })).toHaveAttribute('href', '/package-versions/brevalis/inbound')
    expect(within(nav).getByText('Versie 3')).toBeInTheDocument()
    expect(within(nav).queryByRole('link', { name: 'Versie 3' })).not.toBeInTheDocument()
    expect(nav).toHaveTextContent('Version Control/brevalis/Versie 3')
  })

  it('loads the version of the company, type and version from the URL once when the page opens', async () => {
    answers(v3)
    renderPage()

    await screen.findByText('Omschrijving van de wijziging')

    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(fetchMock).toHaveBeenCalledWith('brevalis', 'inbound', 'v3')
  })

  it('shows the "Actief" label next to the title of the active version', async () => {
    answers({ ...v3, isActive: true })
    renderPage()

    expect(await screen.findByText('Actief')).toBeInTheDocument()
  })

  it('shows no "Actief" label when the version is not active', async () => {
    answers(v3)
    renderPage()

    await screen.findByText('Omschrijving van de wijziging')

    expect(screen.queryByText('Actief')).not.toBeInTheDocument()
  })

  it('shows by whom and when the version was approved', async () => {
    answers(v3)
    renderPage()

    expect(await screen.findByText('Goedgekeurd door Analist A op 12/11/2026 om 10:00')).toBeInTheDocument()
  })

  it('shows only the date of approval when the author is unknown', async () => {
    answers({ ...v3, createdBy: null })
    renderPage()

    expect(await screen.findByText('Goedgekeurd op 12/11/2026 om 10:00')).toBeInTheDocument()
  })

  it('shows only the author when the date of approval is unknown', async () => {
    answers({ ...v3, createdAt: null })
    renderPage()

    expect(await screen.findByText('Goedgekeurd door Analist A')).toBeInTheDocument()
  })

  it('shows no approval line without date and author', async () => {
    answers({ ...v3, createdAt: null, createdBy: null })
    renderPage()

    await screen.findByText('Omschrijving van de wijziging')

    expect(screen.queryByText(/^Goedgekeurd/)).not.toBeInTheDocument()
  })

  it('shows the description of the change in a card', async () => {
    answers(v3)
    renderPage()

    const label = await screen.findByText('Omschrijving van de wijziging')
    expect(label.closest('section')).toHaveTextContent('2 mappings gewijzigd, 1 toegevoegd en 1 verwijderd')
  })

  it('shows "—" in the card when the version has no description', async () => {
    answers({ ...v3, description: null })
    renderPage()

    const label = await screen.findByText('Omschrijving van de wijziging')
    expect(label.nextElementSibling).toHaveTextContent('—')
  })

  it('shows the heading "Wijzigingen tegenover versie 2" and the columns MAPPING, OUDE WAARDE (A) and NIEUWE WAARDE (B)', async () => {
    answers(v3)
    renderPage()

    expect(await screen.findByRole('heading', { name: 'Wijzigingen tegenover versie 2' })).toBeInTheDocument()
    const headers = screen.getAllByRole('columnheader').map((th) => th.textContent)
    expect(headers).toEqual(['MAPPING', 'OUDE WAARDE (A)', 'NIEUWE WAARDE (B)'])
  })

  it('shows one row per changed mapping in the order of the backend', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const mappings = bodyRows().map((tr) => plain(within(tr).getAllByRole('cell')[0]!.textContent))
    expect(mappings).toEqual(['Order/Klant/Naam', 'Order/Referentie', 'Order/Opmerking'])
  })

  it('shows the old and the new value of a changed mapping next to each other', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const cells = cellsOf('Order/Klant/Naam')
    expect(plain(cells[1]!.textContent)).toBe('/order/customer/name')
    expect(plain(cells[2]!.textContent)).toBe('/order/client/name')
  })

  it('shows "—" as old value of an added mapping', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const cells = cellsOf('Order/Referentie')
    expect(cells[1]).toHaveTextContent(/^—$/)
    expect(plain(cells[2]!.textContent)).toBe('/order/reference')
  })

  it('shows "—" as new value of a removed mapping', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const cells = cellsOf('Order/Opmerking')
    expect(plain(cells[1]!.textContent)).toBe('/order/remark')
    expect(cells[2]).toHaveTextContent(/^—$/)
  })

  it('a long path can wrap after every "/"', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    expect(cellsOf('Order/Referentie')[2]!.textContent).toBe('/​order/​reference')
  })

  it('highlights only the characters that differ of a changed mapping', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const cells = cellsOf('Order/Klant/Naam')
    const oldMarks = marks(cells[1]!)
    const newMarks = marks(cells[2]!)
    expect(oldMarks).toHaveLength(1)
    expect(newMarks).toHaveLength(1)
    expect(oldMarks[0]!.tagName).toBe('MARK')
    expect(newMarks[0]!.tagName).toBe('MARK')
    // "/order/c" and "/name" are the same in both versions
    expect(plain(oldMarks[0]!.textContent)).toBe('ustomer')
    expect(plain(newMarks[0]!.textContent)).toBe('lient')
  })

  it('highlights the old value in red and the new value in green', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const cells = cellsOf('Order/Klant/Naam')
    expect(marks(cells[1]!)[0]).toHaveClass('bg-[#ffcecb]')
    expect(marks(cells[2]!)[0]).toHaveClass('bg-[#abf2bc]')
  })

  it('highlights the whole new value of an added mapping', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const cells = cellsOf('Order/Referentie')
    const newMarks = marks(cells[2]!)
    expect(newMarks).toHaveLength(1)
    expect(newMarks[0]!.tagName).toBe('MARK')
    expect(plain(newMarks[0]!.textContent)).toBe('/order/reference')
    expect(newMarks[0]).toHaveClass('bg-[#abf2bc]')
    expect(marks(cells[1]!)).toHaveLength(0)
  })

  it('highlights the whole old value of a removed mapping', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const cells = cellsOf('Order/Opmerking')
    const oldMarks = marks(cells[1]!)
    expect(oldMarks).toHaveLength(1)
    expect(oldMarks[0]!.tagName).toBe('MARK')
    expect(plain(oldMarks[0]!.textContent)).toBe('/order/remark')
    expect(oldMarks[0]).toHaveClass('bg-[#ffcecb]')
    expect(marks(cells[2]!)).toHaveLength(0)
  })

  it('does not highlight the mapping name itself', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    for (const tr of bodyRows()) {
      expect(marks(within(tr).getAllByRole('cell')[0]!)).toHaveLength(0)
    }
  })

  it('says "Geen wijzigingen tegenover versie 2" without a table when nothing changed', async () => {
    answers({ ...v3, changes: [] })
    renderPage()

    expect(await screen.findByText('Geen wijzigingen tegenover versie 2')).toBeInTheDocument()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: /^Wijzigingen tegenover/ })).not.toBeInTheDocument()
  })

  it('the first version says there is no previous version and shows the complete mapping', async () => {
    answers(v1)
    renderPage('/package-versions/brevalis/inbound/v1')

    expect(await screen.findByText('Eerste versie, er is geen vorige versie om mee te vergelijken')).toBeInTheDocument()
    expect(screen.getByRole('heading', { level: 1, name: 'Versie 1' })).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: /^Wijzigingen tegenover/ })).not.toBeInTheDocument()
    expect(screen.queryByText(/^Geen wijzigingen/)).not.toBeInTheDocument()

    const rows = bodyRows().map((tr) => within(tr).getAllByRole('cell').map((td) => plain(td.textContent)))
    expect(rows).toEqual([
      ['Order/Klant/Naam', '—', '/order/customer/name'],
      ['Order/Opmerking', '—', '/order/remark'],
    ])
  })

  it('shows "Versie laden…" while the version is loading', () => {
    fetchMock.mockImplementation(() => new Promise<VersionDetail>(() => { }))
    renderPage()

    expect(screen.getByText('Versie laden…')).toBeInTheDocument()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
    expect(screen.queryByText('Omschrijving van de wijziging')).not.toBeInTheDocument()
  })

  it('shows an error with "Opnieuw proberen" when the version cannot be loaded, and retrying works', async () => {
    answers(new Error('HTTP 502'), v3)
    renderPage()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('De versie kon niet geladen worden.')
    expect(screen.queryByRole('table')).not.toBeInTheDocument()

    await userEvent.click(within(alert).getByRole('button', { name: 'Opnieuw proberen' }))

    expect(await screen.findByRole('table')).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(fetchMock).toHaveBeenLastCalledWith('brevalis', 'inbound', 'v3')
  })

  it('keeps showing the error when retrying fails again', async () => {
    answers(new Error('HTTP 502'))
    renderPage()

    const alert = await screen.findByRole('alert')
    await userEvent.click(within(alert).getByRole('button', { name: 'Opnieuw proberen' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('De versie kon niet geladen worden.')
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })

  it('goes back to the version history via the company in the breadcrumb', async () => {
    answers(v3)
    renderPage()

    await userEvent.click(await screen.findByRole('link', { name: 'brevalis' }))

    expect(screen.getByText('Versiegeschiedenis')).toBeInTheDocument()
  })

  it('goes back to the overview via "Version Control" in the breadcrumb', async () => {
    answers(v3)
    renderPage()

    await userEvent.click(await screen.findByRole('link', { name: 'Version Control' }))

    expect(screen.getByText('Overzicht')).toBeInTheDocument()
  })
})
