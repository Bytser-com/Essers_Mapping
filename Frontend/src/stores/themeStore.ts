import { create } from 'zustand'
import {
  THEME_STORAGE_KEY,
  applyColorSchemeMeta,
  getStoredPreference,
  getSystemScheme,
  resolveScheme,
  toggleColorScheme,
  type ThemePreference,
  type ThemeScheme,
} from '../services/theme'

type ThemeState = {
  preference: ThemePreference
  systemScheme: ThemeScheme
  resolvedScheme: ThemeScheme
  toggleTheme: () => void
  syncWithEnvironment: () => void
}

function readSnapshot() {
  const preference = getStoredPreference()
  const systemScheme = getSystemScheme()
  return {
    preference,
    systemScheme,
    resolvedScheme: resolveScheme(preference, systemScheme),
  }
}

export const useThemeStore = create<ThemeState>()((set, get) => ({
  ...readSnapshot(),

  toggleTheme: () => {
    const nextPreference = toggleColorScheme(get().preference)
    const systemScheme = getSystemScheme()
    set({
      preference: nextPreference,
      systemScheme,
      resolvedScheme: resolveScheme(nextPreference, systemScheme),
    })
  },

  syncWithEnvironment: () => {
    const snapshot = readSnapshot()
    applyColorSchemeMeta(snapshot.preference)
    set(snapshot)
  },
}))

/** Subscribe to OS color-scheme changes and cross-tab localStorage updates. */
export function subscribeToThemeChanges(): () => void {
  if (typeof window === 'undefined') return () => {}

  const sync = () => useThemeStore.getState().syncWithEnvironment()
  sync()

  const mediaQuery =
    typeof window.matchMedia === 'function'
      ? window.matchMedia('(prefers-color-scheme: dark)')
      : null
  const handleStorage = (event: StorageEvent) => {
    if (event.key === null || event.key === THEME_STORAGE_KEY) {
      sync()
    }
  }

  mediaQuery?.addEventListener('change', sync)
  window.addEventListener('storage', handleStorage)

  return () => {
    mediaQuery?.removeEventListener('change', sync)
    window.removeEventListener('storage', handleStorage)
  }
}
