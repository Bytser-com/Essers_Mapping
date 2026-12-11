import { useEffect } from 'react'
import { Outlet } from 'react-router-dom'
import Sidebar from './components/Sidebar'
import { subscribeToLanguageChanges } from './stores/languageStore'
import { subscribeToThemeChanges } from './stores/themeStore'
import { useBackspaceNavigation } from './hooks/useBackspaceNavigation'

function App() {
  useBackspaceNavigation()

  useEffect(() => {
    const unsubscribeTheme = subscribeToThemeChanges()
    const unsubscribeLanguage = subscribeToLanguageChanges()
    return () => {
      unsubscribeTheme()
      unsubscribeLanguage()
    }
  }, [])

  return (
    <div className="flex min-h-screen bg-background text-anthracite">
      <Sidebar />
      <main className="flex-1">
        <Outlet />
      </main>
    </div>
  )
}

export default App
