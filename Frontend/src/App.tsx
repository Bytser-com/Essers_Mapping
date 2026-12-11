import { useEffect } from 'react'
import { Outlet } from 'react-router-dom'
import Sidebar from './components/Sidebar'
import { subscribeToThemeChanges } from './stores/themeStore'

function App() {
  useEffect(() => subscribeToThemeChanges(), [])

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
