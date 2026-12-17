export const THEME_STORAGE_KEY = 'color-scheme'

export type ThemeScheme = 'light' | 'dark'
export type ThemePreference = ThemeScheme | 'system'

export function getSystemScheme(): ThemeScheme {
  if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') {
    return 'light'
  }
  return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'
}

export function getStoredPreference(): ThemePreference {
  try {
    const stored = window.localStorage.getItem(THEME_STORAGE_KEY)
    if (stored === 'light' || stored === 'dark') {
      return stored
    }
  } catch {
    // Storage access can throw when site data is blocked
  }
  return 'system'
}

export function resolveScheme(
  preference: ThemePreference,
  systemScheme: ThemeScheme = getSystemScheme(),
): ThemeScheme {
  return preference === 'system' ? systemScheme : preference
}

export function applyColorSchemeMeta(preference: ThemePreference): void {
  if (typeof document === 'undefined') return
  let meta = document.querySelector<HTMLMetaElement>('meta[name="color-scheme"]')
  if (!meta) {
    meta = document.createElement('meta')
    meta.name = 'color-scheme'
    document.head.appendChild(meta)
  }
  meta.content = preference === 'system' ? 'light dark' : preference
}

/**
 * Two-state toggle that defaults to the OS/browser preference:
 * - Toggling switches to the opposite of the currently rendered scheme.
 * - If that target matches the current system preference, the stored override is removed
 *   so the app follows future system changes again.
 * - Otherwise the target is stored literally in localStorage.
 */
export function toggleColorScheme(currentPreference: ThemePreference): ThemePreference {
  const system = getSystemScheme()
  const rendered = resolveScheme(currentPreference, system)
  const target: ThemeScheme = rendered === 'dark' ? 'light' : 'dark'
  const nextPreference: ThemePreference = target === system ? 'system' : target

  try {
    if (nextPreference === 'system') {
      window.localStorage.removeItem(THEME_STORAGE_KEY)
    } else {
      window.localStorage.setItem(THEME_STORAGE_KEY, nextPreference)
    }
  } catch {
    // Theme still applies to the page even when persistence is blocked
  }

  applyColorSchemeMeta(nextPreference)
  return nextPreference
}
