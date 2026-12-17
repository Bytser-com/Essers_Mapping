import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { translate } from '../../i18n'
import {
  LANGUAGE_STORAGE_KEY,
  getBrowserLanguage,
  getStoredLanguagePreference,
  resolveLanguage,
  selectLanguage,
} from '../../i18n/language'
import { subscribeToLanguageChanges, useLanguageStore } from '../../stores/languageStore'

function setBrowserLanguages(language: string, languages: string[] = [language]) {
  Object.defineProperty(navigator, 'language', { value: language, configurable: true })
  Object.defineProperty(navigator, 'languages', { value: languages, configurable: true })
}

describe('i18n language service & store', () => {
  beforeEach(() => {
    window.localStorage.clear()
    setBrowserLanguages('nl-BE', ['nl-BE', 'nl'])
    useLanguageStore.getState().syncWithEnvironment()
  })

  afterEach(() => {
    setBrowserLanguages('nl-BE', ['nl-BE', 'nl'])
    window.localStorage.clear()
    useLanguageStore.getState().syncWithEnvironment()
  })

  it('detects NL and EN from browser/system settings and falls back to NL', () => {
    setBrowserLanguages('en-US', ['en-US', 'en'])
    expect(getBrowserLanguage()).toBe('en')
    expect(resolveLanguage('system')).toBe('en')

    setBrowserLanguages('nl-NL', ['nl-NL'])
    expect(getBrowserLanguage()).toBe('nl')

    setBrowserLanguages('fr-BE', ['fr-BE', 'de-DE'])
    expect(getBrowserLanguage()).toBe('nl')
  })

  it('stores override when selecting a language different from browser default and clears when matching', () => {
    setBrowserLanguages('nl-BE', ['nl-BE'])
    expect(getStoredLanguagePreference()).toBe('system')

    // Override to EN
    const first = selectLanguage('en')
    expect(first).toBe('en')
    expect(window.localStorage.getItem(LANGUAGE_STORAGE_KEY)).toBe('en')
    expect(document.documentElement.lang).toBe('en')

    // Back to NL (matches browser default) -> clears stored override
    const second = selectLanguage('nl')
    expect(second).toBe('system')
    expect(window.localStorage.getItem(LANGUAGE_STORAGE_KEY)).toBeNull()
    expect(document.documentElement.lang).toBe('nl')
  })

  it('translates and interpolates keys in NL and EN', () => {
    expect(translate('nl', 'upload.maxLengthReached', { max: 20 })).toBe('Maximaal 20 tekens bereikt.')
    expect(translate('en', 'upload.maxLengthReached', { max: 20 })).toBe('Maximum of 20 characters reached.')
  })

  it('syncs store on browser languagechange and cross-tab storage events', () => {
    setBrowserLanguages('nl-BE', ['nl-BE'])
    const unsubscribe = subscribeToLanguageChanges()
    expect(useLanguageStore.getState().language).toBe('nl')

    // Browser switches to EN while following system
    setBrowserLanguages('en-GB', ['en-GB'])
    window.dispatchEvent(new Event('languagechange'))
    expect(useLanguageStore.getState().language).toBe('en')

    // Another tab overrides to NL
    window.localStorage.setItem(LANGUAGE_STORAGE_KEY, 'nl')
    window.dispatchEvent(new StorageEvent('storage', { key: LANGUAGE_STORAGE_KEY, newValue: 'nl' }))
    expect(useLanguageStore.getState().language).toBe('nl')

    unsubscribe()
  })
})
