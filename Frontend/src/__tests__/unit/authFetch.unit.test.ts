import { afterEach, describe, expect, it, vi } from 'vitest'
import { authFetch } from '../../services/authFetch'
import { useAuthStore } from '../../stores/authStore'

describe('authFetch', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
  })

  it('attaches Authorization Bearer token when authenticated', async () => {
    useAuthStore.setState({ status: 'authenticated', accessToken: 'token-123' })
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({ ok: true }), { status: 200 }))
    vi.stubGlobal('fetch', fetchMock)

    const response = await authFetch('/api/version-control/proposals')
    expect(response.status).toBe(200)

    const firstCall = fetchMock.mock.calls[0]
    expect(firstCall).toBeDefined()
    const headers = new Headers((firstCall?.[1] as RequestInit | undefined)?.headers)
    expect(headers.get('Authorization')).toBe('Bearer token-123')
  })

  it('silently refreshes token and retries once on 401 Unauthorized', async () => {
    const refreshMock = vi.fn().mockResolvedValue('fresh-token-456')
    useAuthStore.setState({
      status: 'authenticated',
      accessToken: 'expired-token',
      refreshToken: refreshMock,
    })

    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(new Response(null, { status: 401 }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ ok: true }), { status: 200 }))
    vi.stubGlobal('fetch', fetchMock)

    const response = await authFetch('/api/version-control/proposals')
    expect(response.status).toBe(200)
    expect(refreshMock).toHaveBeenCalledTimes(1)
    expect(fetchMock).toHaveBeenCalledTimes(2)

    const retryCall = fetchMock.mock.calls[1]
    expect(retryCall).toBeDefined()
    expect(new Headers((retryCall?.[1] as RequestInit | undefined)?.headers).get('Authorization')).toBe('Bearer fresh-token-456')
  })

  it('marks session expired when retry still fails with 401', async () => {
    const refreshMock = vi.fn().mockResolvedValue('still-invalid-token')
    const clearMock = vi.fn().mockResolvedValue(undefined)
    useAuthStore.setState({
      status: 'authenticated',
      accessToken: 'expired-token',
      refreshToken: refreshMock,
      clearLocalAuth: clearMock,
    })

    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(new Response(null, { status: 401 }))
      .mockResolvedValueOnce(new Response(null, { status: 401 }))
    vi.stubGlobal('fetch', fetchMock)

    const response = await authFetch('/api/version-control/proposals')
    expect(response.status).toBe(401)
    expect(clearMock).toHaveBeenCalledWith('session_expired')
  })

  it('does not refresh or clear session on 403 Forbidden', async () => {
    const refreshMock = vi.fn()
    const clearMock = vi.fn()
    useAuthStore.setState({
      status: 'authenticated',
      accessToken: 'valid-token-without-role',
      refreshToken: refreshMock,
      clearLocalAuth: clearMock,
    })

    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 403 }))
    vi.stubGlobal('fetch', fetchMock)

    const response = await authFetch('/api/version-control/proposals')
    expect(response.status).toBe(403)
    expect(refreshMock).not.toHaveBeenCalled()
    expect(clearMock).not.toHaveBeenCalled()
  })
})
