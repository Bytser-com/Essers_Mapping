import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  THEME_STORAGE_KEY,
  applyColorSchemeMeta,
  getStoredPreference,
  getSystemScheme,
  resolveScheme,
  toggleColorScheme,
} from '../../services/theme'
import { subscribeToThemeChanges, useThemeStore } from '../../stores/themeStore'

function mockMatchMedia(prefersDark: boolean) {
  const listeners: Array<() => void> = []
  let matches = prefersDark
  const mediaQuery = {
    get matches() {
      return matches
    },
    media: '(prefers-color-scheme: dark)',
    addEventListener: vi.fn((_event: string, listener: () => void) => {
      listeners.push(listener)
    }),
    removeEventListener: vi.fn((_event: string, listener: () => void) => {
      const idx = listeners.indexOf(listener)
      if (idx >= 0) listeners.splice(idx, 1)
    }),
  }
  vi.stubGlobal('matchMedia', vi.fn(() => mediaQuery))
  return {
    setMatches(next: boolean) {
      matches = next
      listeners.forEach((fn) => fn())
    },
    mediaQuery,
  }
}

describe('theme service & store', () => {
  beforeEach(() => {
    window.localStorage.clear()
    document.querySelector('meta[name="color-scheme"]')?.remove()
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('defaults to system preference when nothing is stored', () => {
    mockMatchMedia(true)
    expect(getStoredPreference()).toBe('system')
    expect(getSystemScheme()).toBe('dark')
    expect(resolveScheme('system')).toBe('dark')
  })

  it('stores override when toggling away from system preference and clears when toggling back', () => {
    mockMatchMedia(false)

    // System is light -> toggle to dark stores 'dark'
    const first = toggleColorScheme('system')
    expect(first).toBe('dark')
    expect(window.localStorage.getItem(THEME_STORAGE_KEY)).toBe('dark')
    expect(document.querySelector<HTMLMetaElement>('meta[name="color-scheme"]')?.content).toBe('dark')

    // Toggle back to light (matches system) -> removes stored override and restores 'light dark'
    const second = toggleColorScheme(first)
    expect(second).toBe('system')
    expect(window.localStorage.getItem(THEME_STORAGE_KEY)).toBeNull()
    expect(document.querySelector<HTMLMetaElement>('meta[name="color-scheme"]')?.content).toBe('light dark')
  })

  it('updates meta content cleanly via applyColorSchemeMeta', () => {
    applyColorSchemeMeta('dark')
    expect(document.querySelector<HTMLMetaElement>('meta[name="color-scheme"]')?.content).toBe('dark')
    applyColorSchemeMeta('system')
    expect(document.querySelector<HTMLMetaElement>('meta[name="color-scheme"]')?.content).toBe('light dark')
  })

  it('syncs store with OS color-scheme changes and cross-tab storage events', () => {
    const mm = mockMatchMedia(false)
    const unsubscribe = subscribeToThemeChanges()

    expect(useThemeStore.getState().resolvedScheme).toBe('light')

    // OS switches to dark while following system
    mm.setMatches(true)
    expect(useThemeStore.getState().resolvedScheme).toBe('dark')

    // Another tab sets light override
    window.localStorage.setItem(THEME_STORAGE_KEY, 'light')
    window.dispatchEvent(new StorageEvent('storage', { key: THEME_STORAGE_KEY, newValue: 'light' }))
    expect(useThemeStore.getState().preference).toBe('light')
    expect(useThemeStore.getState().resolvedScheme).toBe('light')

    unsubscribe()
  })
})
