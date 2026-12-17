import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import Sidebar from '../../components/Sidebar'
import { LANGUAGE_STORAGE_KEY } from '../../i18n/language'
import { THEME_STORAGE_KEY } from '../../services/theme'
import { useAuthStore } from '../../stores/authStore'
import { useLanguageStore } from '../../stores/languageStore'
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
    useLanguageStore.getState().syncWithEnvironment()
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    window.localStorage.clear()
    useLanguageStore.getState().syncWithEnvironment()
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

    await userEvent.click(toggle)
    expect(toggle).toHaveAttribute('aria-checked', 'true')
    expect(window.localStorage.getItem(THEME_STORAGE_KEY)).toBe('dark')
    expect(document.querySelector<HTMLMetaElement>('meta[name="color-scheme"]')?.content).toBe('dark')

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

  it('keeps the dialog open when clicking its content and closes through the backdrop button', async () => {
    render(
      <MemoryRouter>
        <Sidebar />
      </MemoryRouter>,
    )

    await userEvent.click(screen.getByRole('button', { name: /Analist A/i }))
    const dialog = screen.getByRole('dialog')
    await userEvent.click(within(dialog).getByRole('heading', { name: 'Analist A' }))
    expect(dialog).toBeInTheDocument()

    await userEvent.click(screen.getByRole('button', { name: 'Instellingen sluiten' }))
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  it('switches language between NL and EN via the language dropdown', async () => {
    render(
      <MemoryRouter>
        <Sidebar />
      </MemoryRouter>,
    )

    await userEvent.click(screen.getByRole('button', { name: /Analist A/i }))
    const dialog = screen.getByRole('dialog')

    const select = within(dialog).getByRole('combobox', { name: 'Taal' })
    expect(select).toHaveValue('nl')

    await userEvent.selectOptions(select, 'en')
    expect(window.localStorage.getItem(LANGUAGE_STORAGE_KEY)).toBe('en')
    expect(within(dialog).getByRole('combobox', { name: 'Language' })).toHaveValue('en')
    expect(within(dialog).getByRole('button', { name: 'Close' })).toBeInTheDocument()
    expect(within(dialog).getByText('Analyst')).toBeInTheDocument()
  })

  it('displays the authenticated user name, role, and triggers logout from the settings dialog', async () => {
    const logoutMock = vi.fn().mockResolvedValue(undefined)
    useAuthStore.setState({
      status: 'authenticated',
      user: {
        id: 'u-42',
        name: 'Lotte Verhoeven',
        username: 'lotte.verhoeven',
        email: 'lotte.verhoeven@essers.com',
        roles: ['analyst'],
        primaryRole: 'analyst',
        hasRequiredRole: true,
      },
      logout: logoutMock,
    })

    render(
      <MemoryRouter>
        <Sidebar />
      </MemoryRouter>,
    )

    const userButton = screen.getByRole('button', { name: /Lotte Verhoeven/i })
    expect(within(userButton).getByText('Lotte Verhoeven')).toBeInTheDocument()
    expect(within(userButton).getByText('Analist')).toBeInTheDocument()

    await userEvent.click(userButton)
    const dialog = screen.getByRole('dialog')
    expect(within(dialog).getByRole('heading', { name: 'Lotte Verhoeven' })).toBeInTheDocument()
    expect(within(dialog).getByText('lotte.verhoeven@essers.com')).toBeInTheDocument()

    await userEvent.click(within(dialog).getByRole('button', { name: 'Uitloggen' }))
    expect(logoutMock).toHaveBeenCalledTimes(1)
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })
})
