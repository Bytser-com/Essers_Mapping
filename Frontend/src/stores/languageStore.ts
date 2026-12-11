import { create } from 'zustand'
import {
  LANGUAGE_STORAGE_KEY,
  applyDocumentLanguage,
  getBrowserLanguage,
  getStoredLanguagePreference,
  resolveLanguage,
  selectLanguage,
  type Language,
  type LanguagePreference,
} from '../i18n/language'

type LanguageState = {
  preference: LanguagePreference
  browserLanguage: Language
  language: Language
  setLanguage: (language: Language) => void
  syncWithEnvironment: () => void
}

function readSnapshot() {
  const preference = getStoredLanguagePreference()
  const browserLanguage = getBrowserLanguage()
  return {
    preference,
    browserLanguage,
    language: resolveLanguage(preference, browserLanguage),
  }
}

export const useLanguageStore = create<LanguageState>()((set) => ({
  ...readSnapshot(),

  setLanguage: (target) => {
    const nextPreference = selectLanguage(target)
    const browserLanguage = getBrowserLanguage()
    set({
      preference: nextPreference,
      browserLanguage,
      language: resolveLanguage(nextPreference, browserLanguage),
    })
  },

  syncWithEnvironment: () => {
    const snapshot = readSnapshot()
    applyDocumentLanguage(snapshot.language)
    set(snapshot)
  },
}))

/** Subscribe to browser language changes and cross-tab localStorage updates. */
export function subscribeToLanguageChanges(): () => void {
  if (typeof window === 'undefined') return () => {}

  const sync = () => useLanguageStore.getState().syncWithEnvironment()
  sync()

  const handleStorage = (event: StorageEvent) => {
    if (event.key === null || event.key === LANGUAGE_STORAGE_KEY) {
      sync()
    }
  }

  window.addEventListener('languagechange', sync)
  window.addEventListener('storage', handleStorage)

  return () => {
    window.removeEventListener('languagechange', sync)
    window.removeEventListener('storage', handleStorage)
  }
}
