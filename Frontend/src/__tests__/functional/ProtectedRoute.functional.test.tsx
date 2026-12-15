import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { describe, expect, it, vi } from 'vitest'
import ProtectedRoute from '../../components/ProtectedRoute'
import { useAuthStore } from '../../stores/authStore'

function renderProtected(initialPath = '/version-control') {
  return render(
    <MemoryRouter initialEntries={[initialPath]}>
      <Routes>
        <Route
          path="*"
          element={
            <ProtectedRoute>
              <div data-testid="protected-content">Geheime pagina</div>
            </ProtectedRoute>
          }
        />
      </Routes>
    </MemoryRouter>,
  )
}

describe('ProtectedRoute access control', () => {
  it('redirects unauthenticated users to Keycloak login with return path', () => {
    const loginMock = vi.fn().mockResolvedValue(undefined)
    useAuthStore.setState({
      status: 'unauthenticated',
      user: null,
      accessToken: null,
      login: loginMock,
    })

    renderProtected('/version-control?company=nouryon')

    expect(screen.getByTestId('auth-redirecting')).toBeInTheDocument()
    expect(screen.queryByTestId('protected-content')).not.toBeInTheDocument()
    expect(loginMock).toHaveBeenCalledWith('/version-control?company=nouryon')
  })

  it('allows an authorized analyst user to view protected content', () => {
    useAuthStore.setState({
      status: 'authenticated',
      user: {
        id: 'analyst-1',
        name: 'Jan Janssens',
        username: 'jan.janssens',
        email: 'jan.janssens@essers.com',
        roles: ['analyst'],
        primaryRole: 'analyst',
        hasRequiredRole: true,
      },
      accessToken: 'valid-jwt',
    })

    renderProtected('/version-control')

    expect(screen.getByTestId('protected-content')).toBeInTheDocument()
  })

  it('shows 403 access denied screen with logout for authenticated users without analyst role', async () => {
    const logoutMock = vi.fn().mockResolvedValue(undefined)
    useAuthStore.setState({
      status: 'authenticated',
      user: {
        id: 'viewer-1',
        name: 'Bezoeker B',
        username: 'bezoeker.b',
        email: 'bezoeker@essers.com',
        roles: ['viewer'],
        primaryRole: 'viewer',
        hasRequiredRole: false,
      },
      accessToken: 'valid-jwt-no-role',
      logout: logoutMock,
    })

    renderProtected('/version-control')

    expect(screen.getByTestId('access-denied-page')).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Geen toegang' })).toBeInTheDocument()
    expect(screen.queryByTestId('protected-content')).not.toBeInTheDocument()

    await userEvent.click(screen.getByRole('button', { name: 'Uitloggen' }))
    expect(logoutMock).toHaveBeenCalledTimes(1)
  })

  it('prompts re-login when the session has expired', async () => {
    const loginMock = vi.fn().mockResolvedValue(undefined)
    useAuthStore.setState({
      status: 'session_expired',
      user: null,
      accessToken: null,
      login: loginMock,
    })

    renderProtected('/version-control')

    expect(screen.getByTestId('session-expired-page')).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'Sessie verlopen' })).toBeInTheDocument()

    await userEvent.click(screen.getByRole('button', { name: 'Opnieuw inloggen' }))
    expect(loginMock).toHaveBeenCalledWith('/version-control')
  })

  it('does not trigger login redirect while logging out', () => {
    const loginMock = vi.fn().mockResolvedValue(undefined)
    useAuthStore.setState({
      status: 'logging_out',
      user: null,
      accessToken: null,
      login: loginMock,
    })

    renderProtected('/version-control')

    expect(screen.getByTestId('auth-loading')).toBeInTheDocument()
    expect(screen.queryByTestId('protected-content')).not.toBeInTheDocument()
    expect(loginMock).not.toHaveBeenCalled()
  })
})
