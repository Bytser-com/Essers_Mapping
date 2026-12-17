import type { TranslationKey } from '../i18n'

type Translate = (key: TranslationKey, params?: Record<string, string | number>) => string

// Keycloak roles that have a translated label
const ROLE_LABELS: Record<string, TranslationKey> = {
  analyst: 'auth.roles.analyst',
  admin: 'auth.roles.admin',
}

// Readable role of the logged-in user for the sidebar and the settings dialog:
// a known Keycloak role is translated, another role is shown as it is
export function roleLabel(primaryRole: string | null | undefined, t: Translate): string {
  const key = primaryRole ? ROLE_LABELS[primaryRole.toLowerCase()] : undefined
  if (key) return t(key)
  return primaryRole || t('auth.roles.noRole')
}
