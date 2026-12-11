import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import Sidebar from '../../components/Sidebar'
import { THEME_STORAGE_KEY } from '../../services/theme'
import { useThemeStore } from '../../stores/themeStore'

function mockSystemLight() {
  vi.stubGlobal(
    'matchMedia',
    vi.fn(() => ({
      matches: false,
      media: '(prefers-color-scheme: dark)',
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
    })),
  )
}

describe('Sidebar user settings dialog & dark mode toggle', () => {
  beforeEach(() => {
    window.localStorage.clear()
    document.querySelector('meta[name="color-scheme"]')?.remove()
    mockSystemLight()
    useThemeStore.getState().syncWithEnvironment()
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('opens settings modal when clicking Analist A and toggles light/dark mode', async () => {
    render(
      <MemoryRouter>
        <Sidebar />
      </MemoryRouter>,
    )

    const userButton = screen.getByRole('button', { name: /Analist A/i })
    await userEvent.click(userButton)

    const dialog = screen.getByRole('dialog')
    expect(within(dialog).getByRole('heading', { name: 'Analist A' })).toBeInTheDocument()

    const toggle = within(dialog).getByRole('switch', { name: 'Donkere modus' })
    expect(toggle).toHaveAttribute('aria-checked', 'false')
    expect(within(dialog).getByText(/systeemvoorkeur/)).toBeInTheDocument()

    await userEvent.click(toggle)
    expect(toggle).toHaveAttribute('aria-checked', 'true')
    expect(window.localStorage.getItem(THEME_STORAGE_KEY)).toBe('dark')
    expect(document.querySelector<HTMLMetaElement>('meta[name="color-scheme"]')?.content).toBe('dark')
    expect(within(dialog).getByText(/handmatig ingesteld/)).toBeInTheDocument()

    await userEvent.click(within(dialog).getByRole('button', { name: 'Sluiten' }))
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  it('closes the settings modal when pressing Escape', async () => {
    render(
      <MemoryRouter>
        <Sidebar />
      </MemoryRouter>,
    )

    await userEvent.click(screen.getByRole('button', { name: /Analist A/i }))
    expect(screen.getByRole('dialog')).toBeInTheDocument()

    await userEvent.keyboard('{Escape}')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })
})
