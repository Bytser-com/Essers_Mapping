export const LANGUAGE_STORAGE_KEY = 'app-language'

export type Language = 'nl' | 'en'
export type LanguagePreference = Language | 'system'

export const SUPPORTED_LANGUAGES: readonly Language[] = ['nl', 'en'] as const

function matchSupportedLanguage(locale?: string | null): Language | null {
  if (!locale) return null
  const base = locale.trim().toLowerCase().split('-')[0]
  if (base === 'nl' || base === 'en') {
    return base
  }
  return null
}

/** Detect the user's preferred supported language from browser/system settings (defaults to 'nl'). */
export function getBrowserLanguage(): Language {
  if (typeof navigator === 'undefined') return 'nl'

  const candidates = Array.isArray(navigator.languages) && navigator.languages.length > 0
    ? navigator.languages
    : [navigator.language]

  for (const locale of candidates) {
    const matched = matchSupportedLanguage(locale)
    if (matched) return matched
  }
  return 'nl'
}

export function getStoredLanguagePreference(): LanguagePreference {
  try {
    const stored = window.localStorage.getItem(LANGUAGE_STORAGE_KEY)
    if (stored === 'nl' || stored === 'en') {
      return stored
    }
  } catch {
    // Storage access can throw when site data is blocked
  }
  return 'system'
}

export function resolveLanguage(
  preference: LanguagePreference,
  browserLanguage: Language = getBrowserLanguage(),
): Language {
  return preference === 'system' ? browserLanguage : preference
}

export function applyDocumentLanguage(language: Language): void {
  if (typeof document === 'undefined') return
  document.documentElement.lang = language
}

/**
 * Override the active language.
 * If the chosen language matches the current browser/system language, the stored override
 * is cleared so the app continues following future browser language changes.
 */
export function selectLanguage(target: Language): LanguagePreference {
  const browserLanguage = getBrowserLanguage()
  const nextPreference: LanguagePreference = target === browserLanguage ? 'system' : target

  try {
    if (nextPreference === 'system') {
      window.localStorage.removeItem(LANGUAGE_STORAGE_KEY)
    } else {
      window.localStorage.setItem(LANGUAGE_STORAGE_KEY, nextPreference)
    }
  } catch {
    // Language still applies even when persistence is blocked
  }

  applyDocumentLanguage(target)
  return nextPreference
}
