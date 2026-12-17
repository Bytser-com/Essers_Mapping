const LOGIN_ENTRANCE_STORAGE_KEY = 'essers.auth.justLoggedIn'

/**
 * Marks that the user just completed an interactive OIDC login callback
 * so the application shell plays the one-time truck delivery entrance.
 */
export function markJustLoggedIn(): void {
  if (typeof window === 'undefined') {
    return
  }
  try {
    window.sessionStorage.setItem(LOGIN_ENTRANCE_STORAGE_KEY, '1')
  } catch {
    // Ignore storage access errors in restricted contexts
  }
}

/**
 * Checks and consumes the one-time post-login entrance flag so normal page
 * refreshes and subsequent navigations do not replay the animation.
 */
export function consumeJustLoggedIn(): boolean {
  if (typeof window === 'undefined') {
    return false
  }
  try {
    const flag = window.sessionStorage.getItem(LOGIN_ENTRANCE_STORAGE_KEY)
    if (flag === '1') {
      window.sessionStorage.removeItem(LOGIN_ENTRANCE_STORAGE_KEY)
      return true
    }
    return false
  } catch {
    return false
  }
}

export function prefersReducedMotion(): boolean {
  if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') {
    return false
  }
  return window.matchMedia('(prefers-reduced-motion: reduce)').matches
}
