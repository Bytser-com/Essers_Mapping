import { UserManager, type User } from 'oidc-client-ts'
import { create } from 'zustand'
import { buildUserManagerSettings, loadRuntimeAuthConfig } from '../auth/authConfig'
import { extractAuthUser, type AuthUser } from '../auth/jwtClaims'

export type AuthStatus =
  | 'idle'
  | 'loading'
  | 'authenticated'
  | 'unauthenticated'
  | 'logging_out'
  | 'session_expired'
  | 'error'

const RETURN_TO_STORAGE_KEY = 'essers.auth.returnTo'

let userManager: UserManager | null = null
let userManagerInitPromise: Promise<UserManager> | null = null
let inFlightRefreshPromise: Promise<string | null> | null = null
let configuredClientId = 'essers-frontend'

function isSafeInternalPath(path: string | null | undefined): path is string {
  return typeof path === 'string' && path.startsWith('/') && !path.startsWith('//') && !path.startsWith('/auth/callback')
}

function saveReturnTo(path: string | undefined): void {
  if (typeof window === 'undefined') {
    return
  }
  try {
    if (isSafeInternalPath(path)) {
      window.sessionStorage.setItem(RETURN_TO_STORAGE_KEY, path)
    } else {
      window.sessionStorage.removeItem(RETURN_TO_STORAGE_KEY)
    }
  } catch {
    // Ignore storage access errors
  }
}

function consumeReturnTo(): string {
  if (typeof window === 'undefined') {
    return '/'
  }
  try {
    const stored = window.sessionStorage.getItem(RETURN_TO_STORAGE_KEY)
    window.sessionStorage.removeItem(RETURN_TO_STORAGE_KEY)
    return isSafeInternalPath(stored) ? stored : '/'
  } catch {
    return '/'
  }
}

function clearReturnTo(): void {
  if (typeof window === 'undefined') {
    return
  }
  try {
    window.sessionStorage.removeItem(RETURN_TO_STORAGE_KEY)
  } catch {
    // Ignore storage access errors
  }
}

function clearOidcSessionStorage(): void {
  if (typeof window === 'undefined') {
    return
  }
  try {
    const keysToRemove: string[] = []
    for (let i = 0; i < window.sessionStorage.length; i += 1) {
      const key = window.sessionStorage.key(i)
      if (key && (key.startsWith('oidc.') || key === RETURN_TO_STORAGE_KEY)) {
        keysToRemove.push(key)
      }
    }
    for (const key of keysToRemove) {
      window.sessionStorage.removeItem(key)
    }
  } catch {
    // Ignore storage access errors
  }
}

async function getOrCreateUserManager(): Promise<UserManager> {
  if (userManager) {
    return userManager
  }
  if (userManagerInitPromise) {
    return userManagerInitPromise
  }

  userManagerInitPromise = (async () => {
    const config = await loadRuntimeAuthConfig()
    configuredClientId = config.oidcClientId
    useAuthStore.setState({ requiredRole: config.oidcRequiredRole })

    const manager = new UserManager(buildUserManagerSettings(config))

    manager.events.addUserLoaded((oidcUser: User) => {
      const requiredRole = useAuthStore.getState().requiredRole
      useAuthStore.setState({
        status: 'authenticated',
        user: extractAuthUser(oidcUser, requiredRole, configuredClientId),
        accessToken: oidcUser.access_token,
        error: null,
      })
    })

    manager.events.addUserUnloaded(() => {
      const currentStatus = useAuthStore.getState().status
      const nextStatus =
        currentStatus === 'session_expired' || currentStatus === 'logging_out'
          ? currentStatus
          : 'unauthenticated'
      useAuthStore.setState({
        status: nextStatus,
        user: null,
        accessToken: null,
      })
    })

    manager.events.addAccessTokenExpired(() => {
      void useAuthStore.getState().refreshToken()
    })

    manager.events.addSilentRenewError(() => {
      void useAuthStore.getState().clearLocalAuth('session_expired')
    })

    manager.events.addUserSignedOut(() => {
      void useAuthStore.getState().clearLocalAuth('unauthenticated')
    })

    userManager = manager
    return manager
  })()

  return userManagerInitPromise
}

export type AuthStoreState = {
  status: AuthStatus
  user: AuthUser | null
  accessToken: string | null
  requiredRole: string
  error: string | null
  initialize: () => Promise<void>
  login: (returnTo?: string) => Promise<void>
  handleCallback: () => Promise<string>
  refreshToken: () => Promise<string | null>
  logout: () => Promise<void>
  clearLocalAuth: (nextStatus?: 'unauthenticated' | 'session_expired' | 'logging_out') => Promise<void>
}

export const useAuthStore = create<AuthStoreState>((set, get) => ({
  status: 'idle',
  user: null,
  accessToken: null,
  requiredRole: 'analyst',
  error: null,

  async initialize() {
    const { status } = get()
    if (status === 'loading' || status === 'authenticated') {
      return
    }
    set({ status: 'loading', error: null })

    try {
      const manager = await getOrCreateUserManager()
      const existingUser = await manager.getUser()

      if (existingUser && !existingUser.expired) {
        set({
          status: 'authenticated',
          user: extractAuthUser(existingUser, get().requiredRole, configuredClientId),
          accessToken: existingUser.access_token,
          error: null,
        })
        return
      }

      if (existingUser?.expired) {
        const refreshedToken = await get().refreshToken()
        if (refreshedToken) {
          return
        }
        await get().clearLocalAuth('session_expired')
        return
      }

      set({ status: 'unauthenticated', user: null, accessToken: null, error: null })
    } catch (err) {
      set({
        status: 'error',
        user: null,
        accessToken: null,
        error: err instanceof Error ? err.message : 'Authentication initialization failed',
      })
    }
  },

  async login(returnTo?: string) {
    saveReturnTo(returnTo)
    const manager = await getOrCreateUserManager()
    await manager.signinRedirect({ state: { returnTo } })
  },

  async handleCallback() {
    set({ status: 'loading', error: null })
    try {
      const manager = await getOrCreateUserManager()
      const oidcUser = await manager.signinRedirectCallback()
      const state = oidcUser.state as { returnTo?: string } | undefined
      const returnTo = isSafeInternalPath(state?.returnTo) ? state.returnTo : consumeReturnTo()
      clearReturnTo()

      set({
        status: 'authenticated',
        user: extractAuthUser(oidcUser, get().requiredRole, configuredClientId),
        accessToken: oidcUser.access_token,
        error: null,
      })
      return returnTo
    } catch (err) {
      await get().clearLocalAuth('unauthenticated')
      set({
        status: 'error',
        error: err instanceof Error ? err.message : 'Login callback failed',
      })
      throw err
    }
  },

  async refreshToken() {
    if (inFlightRefreshPromise) {
      return inFlightRefreshPromise
    }

    inFlightRefreshPromise = (async () => {
      try {
        const manager = await getOrCreateUserManager()
        const renewedUser = await manager.signinSilent()
        if (renewedUser?.access_token && !renewedUser.expired) {
          set({
            status: 'authenticated',
            user: extractAuthUser(renewedUser, get().requiredRole, configuredClientId),
            accessToken: renewedUser.access_token,
            error: null,
          })
          return renewedUser.access_token
        }
        await get().clearLocalAuth('session_expired')
        return null
      } catch {
        await get().clearLocalAuth('session_expired')
        return null
      } finally {
        inFlightRefreshPromise = null
      }
    })()

    return inFlightRefreshPromise
  },

  async logout() {
    let idTokenHint: string | undefined
    try {
      const manager = await getOrCreateUserManager()
      const currentOidcUser = await manager.getUser()
      idTokenHint = currentOidcUser?.id_token

      await get().clearLocalAuth('logging_out')
      await manager.signoutRedirect(idTokenHint ? { id_token_hint: idTokenHint } : undefined)
    } catch {
      await get().clearLocalAuth('unauthenticated')
    }
  },

  async clearLocalAuth(nextStatus = 'unauthenticated') {
    set({
      status: nextStatus,
      user: null,
      accessToken: null,
      error: null,
    })
    clearReturnTo()
    if (userManager) {
      try {
        await userManager.removeUser()
        await userManager.clearStaleState()
      } catch {
        // Fallback cleanup below
      }
    }
    clearOidcSessionStorage()
  },
}))

export function resetAuthManagerForTests(): void {
  userManager = null
  userManagerInitPromise = null
  inFlightRefreshPromise = null
}
