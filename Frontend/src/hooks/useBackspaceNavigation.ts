import { useEffect } from 'react'
import { useLocation, useNavigate } from 'react-router-dom'
import { parentPath } from '../services/navigationTree'

// Backspace in a text field, select or editable element keeps its normal editing behaviour
function isEditable(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false
  if (target.isContentEditable) return true
  return ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName)
}

// Backspace outside input fields goes one level higher in the application:
// Versie → Type → Bedrijf → Version Control → Home, and a proposal → Home
export function useBackspaceNavigation() {
  const navigate = useNavigate()
  const { pathname, search } = useLocation()
  const target = parentPath(pathname, search)

  useEffect(() => {
    function handleKeyDown(event: KeyboardEvent) {
      if (event.key !== 'Backspace' || event.defaultPrevented) return
      if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return
      if (isEditable(event.target) || !target) return
      // Do not navigate away behind an open modal dialog
      if (document.querySelector('dialog[open]')) return

      event.preventDefault()
      void navigate(target)
    }

    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [navigate, target])
}
