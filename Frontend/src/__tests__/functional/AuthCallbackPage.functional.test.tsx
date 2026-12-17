import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { describe, expect, it, vi } from 'vitest'
import AuthCallbackPage from '../../pages/AuthCallbackPage'
import { useAuthStore } from '../../stores/authStore'

describe('AuthCallbackPage cancel and failure handling', () => {
  it('clears local auth and shows clear feedback when SSO login is cancelled (access_denied)', async () => {
    const clearMock = vi.fn().mockResolvedValue(undefined)
    const loginMock = vi.fn().mockResolvedValue(undefined)
    const handleCallbackMock = vi.fn()

    useAuthStore.setState({
      status: 'unauthenticated',
      user: null,
      accessToken: null,
      clearLocalAuth: clearMock,
      login: loginMock,
      handleCallback: handleCallbackMock,
    })

    render(
      <MemoryRouter initialEntries={['/auth/callback?error=access_denied']}>
        <Routes>
          <Route path="/auth/callback" element={<AuthCallbackPage />} />
        </Routes>
      </MemoryRouter>,
    )

    expect(await screen.findByTestId('auth-callback-error')).toBeInTheDocument()
    expect(screen.getByText(/geannuleerd of geweigerd/i)).toBeInTheDocument()
    expect(clearMock).toHaveBeenCalledWith('unauthenticated')
    expect(handleCallbackMock).not.toHaveBeenCalled()

    await userEvent.click(screen.getByRole('button', { name: 'Opnieuw inloggen' }))
    expect(loginMock).toHaveBeenCalledWith('/')
  })
})
