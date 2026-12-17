// Navigation in the sidebar (user story 319): logo to Home, current page marked, clickable
// levels Version Control → Bedrijf → Type → Versie, and Backspace to go back outside input fields.
import { fireEvent, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { Link, MemoryRouter, Route, Routes, useLocation } from 'react-router-dom'
import Sidebar from '../../components/Sidebar'
import { useBackspaceNavigation } from '../../hooks/useBackspaceNavigation'
import VersionControl from '../../pages/VersionControl'
import { fetchPackages, type MappingPackageOverview } from '../../services/mappingPackageOverviewService'
import { useMappingPackageStore } from '../../stores/mappingPackageStore'

vi.mock('../../services/mappingPackageOverviewService', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../services/mappingPackageOverviewService')>()),
  fetchPackages: vi.fn(),
}))

const fetchMock = vi.mocked(fetchPackages)

function renderSidebar(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Sidebar />
    </MemoryRouter>,
  )
}

function treeLinks() {
  const tree = screen.getByRole('list', { name: 'Huidige locatie in Version Control' })
  return within(tree).getAllByRole('link')
}

describe('Sidebar navigation (story 319)', () => {
  it('TC-319-04 opens the home page from the Essers logo', () => {
    renderSidebar('/package-versions/nouryon/inbound/v2')

    expect(screen.getByRole('link', { name: 'Naar de hoofdpagina' })).toHaveAttribute('href', '/')
  })

  it('TC-319-02 shows no Version Control levels on Home', () => {
    renderSidebar('/')

    expect(screen.queryByRole('list', { name: 'Huidige locatie in Version Control' })).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Proposals' })).toHaveAttribute('aria-current', 'page')
  })

  it('TC-319-02 shows customer, type and version as clickable levels on a version page', () => {
    renderSidebar('/package-versions/nouryon/inbound/v2')

    const links = treeLinks()
    expect(links.map((link) => link.textContent)).toEqual(['nouryon', 'inbound', 'Versie 2'])
    expect(links[0]).toHaveAttribute('href', '/version-control?klant=nouryon')
    expect(links[1]).toHaveAttribute('href', '/package-versions/nouryon/inbound')
    expect(links[2]).toHaveAttribute('href', '/package-versions/nouryon/inbound/v2')
    expect(links[2]).toHaveAttribute('aria-current', 'page')
    expect(links[1]).not.toHaveAttribute('aria-current')
  })

  it('TC-319-02 marks the type as current page on the version history', () => {
    renderSidebar('/package-versions/nouryon/outbound')

    const links = treeLinks()
    expect(links.map((link) => link.textContent)).toEqual(['nouryon', 'outbound'])
    expect(links[1]).toHaveAttribute('aria-current', 'page')
  })

  it('TC-319-02 keeps names with special characters intact in the links', () => {
    renderSidebar('/package-versions/Van%20Roey%20%26%20Co/inbound')

    const links = treeLinks()
    expect(links[0]).toHaveTextContent('Van Roey & Co')
    expect(links[0]).toHaveAttribute('href', '/version-control?klant=Van%20Roey%20%26%20Co')
    expect(links[1]).toHaveAttribute('href', '/package-versions/Van%20Roey%20%26%20Co/inbound')
  })

  it('TC-319-02 marks Home and shows the customer below it on a proposal page', () => {
    renderSidebar('/proposals/Klant%20A?proposalType=inbound')

    expect(screen.queryByRole('list', { name: 'Huidige locatie in Version Control' })).not.toBeInTheDocument()
    const tree = screen.getByRole('list', { name: 'Huidige locatie in Proposals' })
    const link = within(tree).getByRole('link', { name: 'Klant A · inbound' })
    expect(link).toHaveAttribute('href', '/proposals/Klant%20A?proposalType=inbound')
    expect(link).toHaveAttribute('aria-current', 'page')
  })

  it('TC-319-02 shows the customer level when Version Control is filtered on a customer', () => {
    renderSidebar('/version-control?klant=nouryon')

    const links = treeLinks()
    expect(links.map((link) => link.textContent)).toEqual(['nouryon'])
    expect(links[0]).toHaveAttribute('aria-current', 'page')
  })
})

describe('Version Control filtered from the sidebar (story 319)', () => {
  const packages: MappingPackageOverview[] = [
    { company: 'brevalis', customerName: 'Brevalis', packageType: 'outbound', latestVersion: 'v4', createdAt: null, createdBy: null },
    { company: 'nouryon', customerName: 'Nouryon', packageType: 'inbound', latestVersion: 'v2', createdAt: null, createdBy: null },
  ]

  beforeEach(() => {
    useMappingPackageStore.setState({ packages: [], loading: false, error: null })
    fetchMock.mockReset()
    fetchMock.mockResolvedValue(packages)
  })

  it('TC-319-02 opens the overview with the search set to the customer', async () => {
    render(
      <MemoryRouter initialEntries={['/version-control?klant=nouryon']}>
        <VersionControl />
      </MemoryRouter>,
    )

    expect(screen.getByRole('searchbox', { name: 'Zoek een klant op naam' })).toHaveValue('nouryon')
    expect(await screen.findByText('Nouryon')).toBeInTheDocument()
    expect(screen.queryByText('Brevalis')).not.toBeInTheDocument()
  })

  it('TC-319-02 clears the sidebar customer level when the search box is cleared or edited', async () => {
    render(
      <MemoryRouter initialEntries={['/version-control?klant=nouryon']}>
        <Sidebar />
        <VersionControl />
      </MemoryRouter>,
    )

    expect(screen.getByRole('list', { name: 'Huidige locatie in Version Control' })).toBeInTheDocument()
    const searchBox = screen.getByRole('searchbox', { name: 'Zoek een klant op naam' })
    await userEvent.clear(searchBox)

    expect(screen.queryByRole('list', { name: 'Huidige locatie in Version Control' })).not.toBeInTheDocument()
    expect(await screen.findByText('Brevalis')).toBeInTheDocument()
  })
})

describe('Backspace navigation (story 319)', () => {
  // Shows the current location so the tests can follow where Backspace goes
  function Page() {
    useBackspaceNavigation()
    const { pathname, search } = useLocation()
    return (
      <div>
        <h1>{`${pathname}${search}`}</h1>
        <input aria-label="Zoekveld" />
        <textarea aria-label="Tekstveld" />
      </div>
    )
  }

  function renderAt(path: string) {
    return render(
      <MemoryRouter initialEntries={[path]}>
        <Routes>
          <Route path="*" element={<Page />} />
        </Routes>
      </MemoryRouter>,
    )
  }

  async function pressBackspaceAndExpect(path: string) {
    fireEvent.keyDown(document.body, { key: 'Backspace' })
    expect(await screen.findByRole('heading', { name: path })).toBeInTheDocument()
  }

  it('TC-319-03 goes one level higher each time: Versie → Type → Bedrijf → Version Control → Home', async () => {
    renderAt('/package-versions/nouryon/inbound/v2')

    await pressBackspaceAndExpect('/package-versions/nouryon/inbound')
    await pressBackspaceAndExpect('/version-control?klant=nouryon')
    await pressBackspaceAndExpect('/version-control')
    await pressBackspaceAndExpect('/')
  })

  it('TC-319-03 goes from a proposal to Home', async () => {
    renderAt('/proposals/Klant%20A?proposalType=inbound')

    await pressBackspaceAndExpect('/')
  })

  it('TC-319-03 does nothing on Home', () => {
    renderAt('/')

    fireEvent.keyDown(document.body, { key: 'Backspace' })

    expect(screen.getByRole('heading', { name: '/' })).toBeInTheDocument()
  })

  it('TC-319-03 keeps normal text editing in input fields and text areas', async () => {
    renderAt('/package-versions/nouryon/inbound/v2')

    const input = screen.getByRole('textbox', { name: 'Zoekveld' })
    await userEvent.type(input, 'abc{Backspace}')
    const textArea = screen.getByRole('textbox', { name: 'Tekstveld' })
    await userEvent.type(textArea, 'xyz{Backspace}')

    expect(input).toHaveValue('ab')
    expect(textArea).toHaveValue('xy')
    expect(screen.getByRole('heading', { name: '/package-versions/nouryon/inbound/v2' })).toBeInTheDocument()
  })

  it('TC-319-03 ignores Backspace with a modifier key', () => {
    renderAt('/package-versions/nouryon/inbound/v2')

    fireEvent.keyDown(document.body, { key: 'Backspace', ctrlKey: true })

    expect(screen.getByRole('heading', { name: '/package-versions/nouryon/inbound/v2' })).toBeInTheDocument()
  })

  it('TC-319-03 ignores Backspace while a modal dialog is open', async () => {
    function DialogPage() {
      useBackspaceNavigation()
      return (
        <div>
          <h1>Met dialoog</h1>
          <dialog open>
            <button type="button">Annuleren</button>
          </dialog>
        </div>
      )
    }

    render(
      <MemoryRouter initialEntries={['/']}>
        <Routes>
          <Route path="/" element={<Link to="/version-control">Open</Link>} />
          <Route path="/version-control" element={<DialogPage />} />
        </Routes>
      </MemoryRouter>,
    )

    await userEvent.click(screen.getByRole('link', { name: 'Open' }))
    expect(screen.getByRole('heading', { name: 'Met dialoog' })).toBeInTheDocument()

    fireEvent.keyDown(screen.getByRole('button', { name: 'Annuleren' }), { key: 'Backspace' })

    expect(screen.getByRole('heading', { name: 'Met dialoog' })).toBeInTheDocument()
  })
})
