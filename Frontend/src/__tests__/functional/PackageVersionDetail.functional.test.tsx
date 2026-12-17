// One version of a mapping package – functional tests for src/pages/PackageVersionDetail.tsx (user story 62):
// title, breadcrumb, approval, description, the changes compared to the previous version with the
// differences highlighted, no changes, first version, loading, error + retry.
// User story 317: the "Activeren" button with its confirmation dialog.
// The backend is replaced by mocks of fetchVersionChanges and setActivePackage; the version lives in
// stores/mappingPackageStore.ts.
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { Link, MemoryRouter, Route, Routes } from 'react-router-dom'
import PackageVersionDetail from '../../pages/PackageVersionDetail'
import {
  fetchVersionChanges,
  setActivePackage,
  type MappingPackageOverview,
  type PackageVersionDetail as VersionDetail,
} from '../../services/mappingPackageOverviewService'
import { useMappingPackageStore } from '../../stores/mappingPackageStore'

// Keep the real types and helpers but replace the API call
vi.mock('../../services/mappingPackageOverviewService', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../services/mappingPackageOverviewService')>()),
  fetchVersionChanges: vi.fn(),
  setActivePackage: vi.fn(),
}))

const fetchMock = vi.mocked(fetchVersionChanges)
const activateMock = vi.mocked(setActivePackage)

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

// The package as the backend returns it after v3 became the active version
const ACTIVATED: MappingPackageOverview = {
  company: 'brevalis',
  latestVersion: 'v3',
  createdAt: '2026-11-12T10:00:00',
  createdBy: 'Analist A',
  customerName: 'Brevalis',
  packageType: 'inbound',
  activeVersion: 'v3',
  activeUpdatedAt: '2026-12-01T09:15:00',
  activeUpdatedBy: 'analist',
}

// The "Activeren" button next to the title (not the one in the dialog)
function activateButton() {
  return screen.getAllByRole('button', { name: 'Activeren' }).find((button) => !button.closest('dialog'))!
}

// Opens the confirmation dialog of the version that is shown
async function openActivateDialog() {
  await userEvent.click(activateButton())
  return screen.getByRole('dialog')
}

// The data rows of the table, without the header row
function bodyRows() {
  return screen.getAllByRole('row').slice(1)
}

// The cells (mapping, old value, new value) of the row of a mapping
function cellsOf(mapping: string) {
  const row = bodyRows().find((tr) => within(tr).getAllByRole('cell')[0]!.textContent === mapping)
  return within(row!).getAllByRole('cell')
}

// The highlighted parts of a cell
function marks(cell: HTMLElement) {
  return Array.from(cell.querySelectorAll('mark'))
}

describe('PackageVersionDetail', () => {
  beforeEach(() => {
    fetchMock.mockReset()
    activateMock.mockReset()
    // Every test starts with an empty store
    useMappingPackageStore.setState({
      versionDetail: null,
      versionDetailLoading: false,
      versionDetailError: null,
      activateError: null,
    })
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

    const mappings = bodyRows().map((tr) => within(tr).getAllByRole('cell')[0]!.textContent)
    expect(mappings).toEqual(['Order/Klant/Naam', 'Order/Referentie', 'Order/Opmerking'])
  })

  it('shows the old and the new value of a changed mapping next to each other', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const cells = cellsOf('Order/Klant/Naam')
    expect(cells[1]!.textContent).toBe('/order/customer/name')
    expect(cells[2]!.textContent).toBe('/order/client/name')
  })

  it('shows "—" as old value of an added mapping', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const cells = cellsOf('Order/Referentie')
    expect(cells[1]).toHaveTextContent(/^—$/)
    expect(cells[2]!.textContent).toBe('/order/reference')
  })

  it('shows "—" as new value of a removed mapping', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const cells = cellsOf('Order/Opmerking')
    expect(cells[1]!.textContent).toBe('/order/remark')
    expect(cells[2]).toHaveTextContent(/^—$/)
  })

  it('a long path can wrap after every "/"', async () => {
    answers(v3)
    renderPage()

    await screen.findByRole('table')

    const cell = cellsOf('Order/Referentie')[2]!
    expect(cell.textContent).toBe('/order/reference')
    expect(cell.querySelectorAll('wbr')).toHaveLength(2)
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
    expect(oldMarks[0]!.textContent).toBe('ustomer')
    expect(newMarks[0]!.textContent).toBe('lient')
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
    expect(newMarks[0]!.textContent).toBe('/order/reference')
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
    expect(oldMarks[0]!.textContent).toBe('/order/remark')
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

    const rows = bodyRows().map((tr) => within(tr).getAllByRole('cell').map((td) => td.textContent))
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

  // ---- User story 317: activate a version ----

  it('the "Activeren" button is disabled for the active version', async () => {
    answers({ ...v3, isActive: true })
    renderPage()

    await screen.findByText('Actief')

    expect(activateButton()).toBeDisabled()
  })

  it('the "Activeren" button is enabled for a version that is not active', async () => {
    answers(v3)
    renderPage()

    await screen.findByText('Omschrijving van de wijziging')

    expect(activateButton()).toBeEnabled()
  })

  it('the "Activeren" button is disabled while the version is loading', () => {
    fetchMock.mockImplementation(() => new Promise<VersionDetail>(() => { }))
    renderPage()

    expect(activateButton()).toBeDisabled()
  })

  it('shows no confirmation dialog before "Activeren" is clicked', async () => {
    answers(v3)
    renderPage()

    await screen.findByText('Omschrijving van de wijziging')

    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  it('"Activeren" opens the dialog "Versie 3 activeren" with the question "Ben je zeker…"', async () => {
    answers(v3)
    renderPage()
    await screen.findByText('Omschrijving van de wijziging')

    const dialog = await openActivateDialog()

    expect(dialog).toHaveAccessibleName('Versie 3 activeren')
    expect(within(dialog).getByRole('heading', { name: 'Versie 3 activeren' })).toBeInTheDocument()
    expect(within(dialog).getByText(/^Ben je zeker dat je versie 3 de actieve versie wil maken\?/)).toHaveTextContent(
      'De huidige actieve versie wordt vervangen.',
    )
    expect(within(dialog).getByRole('button', { name: 'Annuleren' })).toBeEnabled()
    expect(within(dialog).getByRole('button', { name: 'Activeren' })).toBeEnabled()
    expect(activateMock).not.toHaveBeenCalled()
  })

  it('"Annuleren" closes the dialog without activating anything', async () => {
    answers(v3)
    renderPage()
    await screen.findByText('Omschrijving van de wijziging')

    const dialog = await openActivateDialog()
    await userEvent.click(within(dialog).getByRole('button', { name: 'Annuleren' }))

    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(activateMock).not.toHaveBeenCalled()
    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(screen.queryByText(/is nu de actieve versie/)).not.toBeInTheDocument()
    expect(screen.queryByText('Actief')).not.toBeInTheDocument()
    expect(activateButton()).toBeEnabled()
  })

  it('"Activeren" in the dialog activates the company, type and version, closes the dialog and shows the success message', async () => {
    answers(v3, { ...v3, isActive: true })
    activateMock.mockResolvedValue(ACTIVATED)
    renderPage()
    await screen.findByText('Omschrijving van de wijziging')

    const dialog = await openActivateDialog()
    await userEvent.click(within(dialog).getByRole('button', { name: 'Activeren' }))

    expect(await screen.findByRole('status')).toHaveTextContent('Versie 3 is nu de actieve versie.')
    expect(activateMock).toHaveBeenCalledTimes(1)
    expect(activateMock).toHaveBeenCalledWith('brevalis', 'inbound', 'v3', undefined)
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('after activating, the version is loaded again: the "Actief" label is shown and the button is disabled', async () => {
    answers(v3, { ...v3, isActive: true })
    activateMock.mockResolvedValue(ACTIVATED)
    renderPage()
    await screen.findByText('Omschrijving van de wijziging')

    const dialog = await openActivateDialog()
    await userEvent.click(within(dialog).getByRole('button', { name: 'Activeren' }))

    expect(await screen.findByText('Actief')).toBeInTheDocument()
    expect(activateButton()).toBeDisabled()
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(fetchMock).toHaveBeenLastCalledWith('brevalis', 'inbound', 'v3')
    // The changes are shown again, the page is not reloaded
    expect(screen.getByRole('table')).toBeInTheDocument()
  })

  it('shows "De versie kon niet geactiveerd worden." when activating fails, and the version stays not active', async () => {
    answers(v3)
    activateMock.mockRejectedValue(new Error('Setting active package failed (HTTP 502)'))
    renderPage()
    await screen.findByText('Omschrijving van de wijziging')

    const dialog = await openActivateDialog()
    await userEvent.click(within(dialog).getByRole('button', { name: 'Activeren' }))

    expect(await screen.findByRole('alert')).toHaveTextContent('De versie kon niet geactiveerd worden.')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(screen.queryByText(/is nu de actieve versie/)).not.toBeInTheDocument()
    expect(screen.queryByText('Actief')).not.toBeInTheDocument()
    expect(activateButton()).toBeEnabled()
    expect(fetchMock).toHaveBeenCalledTimes(1)
    // The version itself is still shown
    expect(screen.getByRole('table')).toBeInTheDocument()
  })

  it('trying again after a failure clears the error message and activates the version', async () => {
    answers(v3, { ...v3, isActive: true })
    activateMock.mockRejectedValueOnce(new Error('Setting active package failed (HTTP 502)')).mockResolvedValueOnce(ACTIVATED)
    renderPage()
    await screen.findByText('Omschrijving van de wijziging')

    await userEvent.click(within(await openActivateDialog()).getByRole('button', { name: 'Activeren' }))
    await screen.findByRole('alert')
    await userEvent.click(within(await openActivateDialog()).getByRole('button', { name: 'Activeren' }))

    expect(await screen.findByRole('status')).toHaveTextContent('Versie 3 is nu de actieve versie.')
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(activateMock).toHaveBeenCalledTimes(2)
  })

  it('while activating, the buttons are disabled and the dialog says "Activeren…"', async () => {
    answers(v3, { ...v3, isActive: true })
    let answer: (pkg: MappingPackageOverview) => void = () => { }
    activateMock.mockImplementation(() => new Promise<MappingPackageOverview>((resolve) => { answer = resolve }))
    renderPage()
    await screen.findByText('Omschrijving van de wijziging')

    const dialog = await openActivateDialog()
    await userEvent.click(within(dialog).getByRole('button', { name: 'Activeren' }))

    expect(within(dialog).getByRole('button', { name: 'Activeren…' })).toBeDisabled()
    expect(within(dialog).getByRole('button', { name: 'Annuleren' })).toBeDisabled()
    expect(within(dialog).queryByRole('button', { name: 'Activeren' })).not.toBeInTheDocument()
    expect(activateButton()).toBeDisabled()

    answer(ACTIVATED)

    expect(await screen.findByRole('status')).toHaveTextContent('Versie 3 is nu de actieve versie.')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  it('the success message is not shown anymore after opening another version', async () => {
    answers(v3, { ...v3, isActive: true }, { ...v3, version: 'v2', previousVersion: 'v1' })
    activateMock.mockResolvedValue(ACTIVATED)
    render(
      <MemoryRouter initialEntries={['/package-versions/brevalis/inbound/v3']}>
        <Link to="/package-versions/brevalis/inbound/v2">Versie 2 openen</Link>
        <Routes>
          <Route path="/package-versions/:company/:packageType/:version" element={<PackageVersionDetail />} />
        </Routes>
      </MemoryRouter>,
    )
    await screen.findByText('Omschrijving van de wijziging')
    await userEvent.click(within(await openActivateDialog()).getByRole('button', { name: 'Activeren' }))
    await screen.findByText('Versie 3 is nu de actieve versie.')

    await userEvent.click(screen.getByRole('link', { name: 'Versie 2 openen' }))

    expect(await screen.findByRole('heading', { level: 1, name: 'Versie 2' })).toBeInTheDocument()
    await waitFor(() => expect(fetchMock).toHaveBeenLastCalledWith('brevalis', 'inbound', 'v2'))
    expect(screen.queryByRole('status')).not.toBeInTheDocument()
    expect(screen.queryByText(/is nu de actieve versie/)).not.toBeInTheDocument()
  })

  it('the error message is not shown anymore after opening another version', async () => {
    const v2: VersionDetail = { ...v3, version: 'v2', previousVersion: 'v1' }
    answers(v2, v3)
    activateMock.mockRejectedValue(new Error('Setting active package failed (HTTP 502)'))
    render(
      <MemoryRouter initialEntries={['/package-versions/brevalis/inbound/v2']}>
        <Link to="/package-versions/brevalis/inbound/v3">Versie 3 openen</Link>
        <Routes>
          <Route path="/package-versions/:company/:packageType/:version" element={<PackageVersionDetail />} />
        </Routes>
      </MemoryRouter>,
    )
    await screen.findByText('Omschrijving van de wijziging')
    await userEvent.click(within(await openActivateDialog()).getByRole('button', { name: 'Activeren' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('De versie kon niet geactiveerd worden.')

    await userEvent.click(screen.getByRole('link', { name: 'Versie 3 openen' }))

    expect(await screen.findByRole('heading', { level: 1, name: 'Versie 3' })).toBeInTheDocument()
    await screen.findByText('Omschrijving van de wijziging')
    expect(fetchMock).toHaveBeenLastCalledWith('brevalis', 'inbound', 'v3')
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(screen.queryByText('De versie kon niet geactiveerd worden.')).not.toBeInTheDocument()
  })
})
