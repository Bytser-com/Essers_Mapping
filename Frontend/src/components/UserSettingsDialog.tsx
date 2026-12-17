import { useEffect } from 'react'
import avatar from '../assets/sidebar/avatar.svg'
import { useTranslation } from '../i18n'
import type { Language } from '../i18n/language'
import { useAuthStore } from '../stores/authStore'
import { useThemeStore } from '../stores/themeStore'

type UserSettingsDialogProps = {
  onClose: () => void
}

// Icons on both sides of the dark mode switch
function SunIcon() {
  return (
    <svg
      width="14"
      height="14"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <circle cx="12" cy="12" r="4" />
      <path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41" />
    </svg>
  )
}

function MoonIcon() {
  return (
    <svg
      width="14"
      height="14"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      <path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z" />
    </svg>
  )
}

// Settings of the logged-in user (story 320): dark mode, language and log out.
// Opened from the user at the bottom of the sidebar.
export default function UserSettingsDialog({ onClose }: Readonly<UserSettingsDialogProps>) {
  const { t, language, setLanguage } = useTranslation()
  const user = useAuthStore((state) => state.user)
  const logout = useAuthStore((state) => state.logout)
  const resolvedScheme = useThemeStore((state) => state.resolvedScheme)
  const toggleTheme = useThemeStore((state) => state.toggleTheme)
  const isDark = resolvedScheme === 'dark'

  const displayName = user?.name || t('sidebar.role')
  // Keycloak role as a translated label; an unknown role is shown as it is
  const roleKey = user?.primaryRole?.toLowerCase()
  const displayRole =
    roleKey === 'analyst'
      ? t('auth.roles.analyst')
      : roleKey === 'admin'
        ? t('auth.roles.admin')
        : user?.primaryRole || t('auth.roles.noRole')

  // Escape closes the dialog, like the other dialogs of the app
  useEffect(() => {
    function handleKeyDown(event: KeyboardEvent) {
      if (event.key === 'Escape') {
        onClose()
      }
    }
    document.addEventListener('keydown', handleKeyDown)
    return () => document.removeEventListener('keydown', handleKeyDown)
  }, [onClose])

  return (
    <div
      className="dialog-backdrop-enter fixed inset-0 z-50 flex items-center justify-center bg-black/45 p-4"
    >
      {/* Clicking next to the dialog closes it; tabIndex -1 keeps this button out of the Tab order */}
      <button
        type="button"
        aria-label={t('settings.closeBackdropAriaLabel')}
        tabIndex={-1}
        className="absolute inset-0 cursor-default"
        onClick={onClose}
      />
      <dialog
        open
        aria-labelledby="user-settings-title"
        className="dialog-panel-enter relative m-0 flex w-full max-w-md flex-col gap-5 rounded-large border border-line-grey bg-surface p-6 text-anthracite shadow-xl"
      >
        <div className="flex items-start justify-between gap-4">
          <div className="flex items-center gap-3">
            <img
              src={avatar}
              alt=""
              width={40}
              height={40}
              className="rounded-full bg-[#a50000] p-1"
            />
            <div className="flex flex-col">
              <h2 id="user-settings-title" className="m-0 font-title text-lg font-bold text-anthracite">
                {displayName}
              </h2>
              <p className="m-0 text-xs text-grey">{displayRole}</p>
              {user?.email && <p className="m-0 text-[11px] text-grey/80">{user.email}</p>}
            </div>
          </div>

          <div className="flex flex-col items-end gap-2">
            <button
              type="button"
              role="switch"
              aria-checked={isDark}
              aria-label={t('settings.darkModeAriaLabel')}
              title={isDark ? t('settings.switchToLight') : t('settings.switchToDark')}
              onClick={toggleTheme}
              className="inline-flex cursor-pointer items-center gap-2 rounded-full border border-line-grey bg-background px-2.5 py-1.5 text-xs font-medium text-anthracite transition-colors hover:border-anthracite/40"
            >
              <span className={isDark ? 'text-grey' : 'text-anthracite'}>
                <SunIcon />
              </span>
              <span
                className={`relative inline-flex h-5 w-9 shrink-0 items-center rounded-full transition-colors ${
                  isDark ? 'bg-[#a50000]' : 'bg-mid-grey/60'
                }`}
              >
                <span
                  className={`inline-block size-3.5 rounded-full bg-white shadow-xs transition-transform ${
                    isDark ? 'translate-x-4.5' : 'translate-x-0.5'
                  }`}
                />
              </span>
              <span className={isDark ? 'text-anthracite' : 'text-grey'}>
                <MoonIcon />
              </span>
            </button>

            <div className="relative">
              <select
                aria-label={t('settings.languageAriaLabel')}
                value={language}
                onChange={(event) => setLanguage(event.target.value as Language)}
                className="cursor-pointer appearance-none rounded-small border border-line-grey bg-background py-1.5 pr-7 pl-3 text-xs font-semibold text-anthracite transition-colors hover:border-anthracite/40 focus:border-anthracite focus:outline-none"
              >
                <option value="nl">{t('settings.languageOptions.nl')}</option>
                <option value="en">{t('settings.languageOptions.en')}</option>
              </select>
              <span className="pointer-events-none absolute inset-y-0 right-2 flex items-center text-[10px] text-grey">
                ▾
              </span>
            </div>
          </div>
        </div>

        <div className="flex items-center justify-between gap-3 border-t border-line-grey pt-4">
          <button
            type="button"
            className="btn border-[#a50000]/30 text-[#a50000] hover:bg-[#a50000]/10"
            onClick={() => {
              // Close first, so the dialog is gone while the browser goes to Keycloak
              onClose()
              void logout()
            }}
          >
            {t('auth.logout')}
          </button>
          <button type="button" className="btn" onClick={onClose}>
            {t('common.close')}
          </button>
        </div>
      </dialog>
    </div>
  )
}
