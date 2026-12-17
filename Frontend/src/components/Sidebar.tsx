import { useState } from 'react'
import { Link, NavLink, useLocation } from 'react-router-dom'
import logoHEssers from '../assets/sidebar/logo-hessers.png'
import iconHome from '../assets/sidebar/icon-home.svg'
import iconHomeActive from '../assets/sidebar/icon-home-active.svg'
import iconVersionControl from '../assets/sidebar/icon-version-control.svg'
import iconVersionControlActive from '../assets/sidebar/icon-version-control-active.svg'
import avatar from '../assets/sidebar/avatar.svg'
import { roleLabel } from '../auth/roleLabel'
import { useTranslation } from '../i18n'
import { useAuthStore } from '../stores/authStore'
import UserSettingsDialog from './UserSettingsDialog'
import {
  HOME_PATH,
  VERSION_CONTROL_PATH,
  currentLocation,
  type NavigationLevel,
  type NavigationSection,
} from '../services/navigationTree'

type NavItem = {
  label: string
  to: string
  section: NavigationSection
  icon: string
  activeIcon: string
}

// Tree in the sidebar: the first line starts below the icon of the section. Each next level starts
// on the arrow line of the level above it, so all arrows form one connected path.
const TREE_FIRST_LINE_X = 18
const TREE_INDENT = 12
const TREE_LINE_WIDTH = 18
const TREE_TEXT_OFFSET = 26

const TREE_LABELS: Record<NavigationSection, string> = {
  home: 'Huidige locatie in Proposals',
  'version-control': 'Huidige locatie in Version Control',
}

const navItems: NavItem[] = [
  { label: 'Proposals', to: HOME_PATH, section: 'home', icon: iconHome, activeIcon: iconHomeActive },
  {
    label: 'Version Control',
    to: VERSION_CONTROL_PATH,
    section: 'version-control',
    icon: iconVersionControl,
    activeIcon: iconVersionControlActive,
  },
]

// Red sidebar on every page: logo to the proposals, the navigation with the current location
// (story 319) and the logged-in user, who opens the settings (story 320)
function Sidebar() {
  const { t } = useTranslation()
  const user = useAuthStore((state) => state.user)
  const [isSettingsOpen, setIsSettingsOpen] = useState(false)
  const { pathname, search } = useLocation()
  const location = currentLocation(pathname, search)

  const displayName = user?.name || t('sidebar.role')
  const displayRole = roleLabel(user?.primaryRole, t)

  return (
    <>
      <aside className="sticky top-0 flex h-screen w-[232px] shrink-0 flex-col gap-[6px] bg-[#a50000] px-4 py-5">
      <div className="flex flex-col items-start gap-[10px] px-2 pt-1 pb-5">
        <Link to="/" aria-label="Naar de hoofdpagina" className="rounded-md focus-visible:outline-2 focus-visible:outline-white/70">
          <img src={logoHEssers} alt="H.Essers" className="h-[78px] w-[96px]" />
        </Link>
        <p className="font-['Montserrat',sans-serif] text-[15px] font-bold whitespace-nowrap text-white">
          {t('sidebar.appName')}
        </p>
      </div>

      <nav className="flex flex-col gap-[6px]">
        {navItems.map((item) => {
          const inSection = location.section === item.section
          const tree: NavigationLevel[] = inSection ? location.levels : []
          const currentLevel = tree.length - 1

          return (
            <div key={item.to} className="flex flex-col gap-[2px]">
              <NavLink
                to={item.to}
                end
                className={({ isActive }) =>
                  `flex w-full items-center gap-[10px] rounded-lg px-[10px] py-[9px] text-[14px] ${
                    isActive || inSection
                      ? 'bg-white/[0.18] font-semibold text-white'
                      : 'font-medium text-white/80 hover:bg-white/10'
                  }`
                }
              >
                {({ isActive }) => (
                  <>
                    <img src={isActive || inSection ? item.activeIcon : item.icon} alt="" width={18} height={18} />
                    <span className="flex-1 text-left">{item.label}</span>
                  </>
                )}
              </NavLink>

              {tree.length > 0 && (
                <ul aria-label={TREE_LABELS[item.section]} className="m-0 flex list-none flex-col gap-[2px] p-0">
                  {tree.map((level, index) => {
                    const isCurrent = index === currentLevel
                    // A line down from the level above (its arrow line, or the Version Control item), then an arrow to the right
                    const lineX = TREE_FIRST_LINE_X + index * TREE_INDENT
                    const lineTop = index === 0 ? '-2px' : 'calc(-50% - 2px)'
                    const lineHeight = index === 0 ? 'calc(50% + 2px)' : 'calc(100% + 2px)'
                    const lineColor = isCurrent ? 'border-white' : 'border-white/45'
                    return (
                      <li key={level.to} className="relative" style={{ paddingLeft: `${lineX + TREE_TEXT_OFFSET}px` }}>
                        <span
                          aria-hidden="true"
                          data-testid="tree-connector"
                          className={`pointer-events-none absolute rounded-bl-[5px] border-b-2 border-l-2 ${lineColor}`}
                          style={{ left: `${lineX}px`, top: lineTop, height: lineHeight, width: `${TREE_LINE_WIDTH}px` }}
                        />
                        <svg
                          aria-hidden="true"
                          viewBox="0 0 6 10"
                          width={6}
                          height={10}
                          className={`pointer-events-none absolute top-1/2 -translate-y-1/2 ${isCurrent ? 'text-white' : 'text-white/45'}`}
                          style={{ left: `${lineX + TREE_LINE_WIDTH - 2}px` }}
                        >
                          <path d="M1 1l4 4-4 4" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" />
                        </svg>
                        <Link
                          to={level.to}
                          aria-current={isCurrent ? 'page' : undefined}
                          title={level.label}
                          className={`flex items-center truncate rounded-md px-[8px] py-[6px] text-[13px] ${
                            isCurrent
                              ? 'bg-white/[0.12] font-semibold text-white'
                              : 'font-medium text-white/75 hover:bg-white/10 hover:text-white'
                          }`}
                        >
                          <span className="truncate">{level.label}</span>
                        </Link>
                      </li>
                    )
                  })}
                </ul>
              )}
            </div>
          )
        })}
      </nav>

      <div className="flex-1" />

      <div className="border-t border-white/25 pt-2">
        <button
          type="button"
          onClick={() => setIsSettingsOpen(true)}
          aria-label={t('sidebar.settingsAriaLabel', { name: displayName })}
          className="flex w-full cursor-pointer items-center gap-[10px] rounded-lg px-2 py-[10px] text-left transition-colors hover:bg-white/10 focus-visible:outline-2 focus-visible:outline-white/70"
        >
          <img src={avatar} alt="" width={32} height={32} />
          <div className="flex min-w-0 flex-col whitespace-nowrap">
            <p className="truncate text-[13px] font-semibold text-white">{displayName}</p>
            <p className="truncate text-[12px] text-white/75">{displayRole}</p>
          </div>
        </button>
      </div>
      </aside>

      {isSettingsOpen && <UserSettingsDialog onClose={() => setIsSettingsOpen(false)} />}
    </>
  )
}

export default Sidebar
