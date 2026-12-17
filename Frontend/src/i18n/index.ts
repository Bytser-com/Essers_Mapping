import { useCallback } from 'react'
import { useLanguageStore } from '../stores/languageStore'
import type { Language } from './language'
import en from './locales/en'
import nl, { type Translations } from './locales/nl'

const dictionaries: Record<Language, typeof en | Translations> = { nl, en }

type Join<K, P> = K extends string ? (P extends string ? `${K}.${P}` : never) : never
type LeafKeys<T> = {
  [K in keyof T]: T[K] extends string ? K : Join<K, LeafKeys<T[K]>>
}[keyof T]

export type TranslationKey = LeafKeys<Translations>

function lookup(dict: Record<string, unknown>, key: string): string {
  const parts = key.split('.')
  let current: unknown = dict
  for (const part of parts) {
    if (current && typeof current === 'object' && part in current) {
      current = (current as Record<string, unknown>)[part]
    } else {
      return key
    }
  }
  return typeof current === 'string' ? current : key
}

function interpolate(template: string, params?: Record<string, string | number>): string {
  if (!params) return template
  return template.replace(/\{\{(\w+)\}\}/g, (_, name: string) =>
    params[name] !== undefined ? String(params[name]) : `{{${name}}}`,
  )
}

export function translate(
  language: Language,
  key: TranslationKey,
  params?: Record<string, string | number>,
): string {
  const raw = lookup(dictionaries[language] as Record<string, unknown>, key)
  return interpolate(raw, params)
}

/** Non-React translation helper (for stores/services). */
export function t(key: TranslationKey, params?: Record<string, string | number>): string {
  return translate(useLanguageStore.getState().language, key, params)
}

/** React hook returning a reactive `t` function, current `language`, and `setLanguage`. */
export function useTranslation() {
  const language = useLanguageStore((state) => state.language)
  const setLanguage = useLanguageStore((state) => state.setLanguage)
  const boundT = useCallback(
    (key: TranslationKey, params?: Record<string, string | number>) => translate(language, key, params),
    [language],
  )
  return { t: boundT, language, setLanguage }
}
