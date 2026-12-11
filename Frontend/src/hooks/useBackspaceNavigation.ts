import { useEffect } from 'react'
import { useLocation, useNavigate } from 'react-router-dom'

// Backspace in a text field, select or editable element keeps its normal editing behaviour
function isEditable(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false
  if (target.isContentEditable) return true
  return ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName)
}

// Backspace outside input fields goes back to the previous page within the application
export function useBackspaceNavigation() {
  const navigate = useNavigate()
  // The first page opened in this tab has key 'default': there is no earlier app page to return to
  const canGoBack = useLocation().key !== 'default'

  useEffect(() => {
    function handleKeyDown(event: KeyboardEvent) {
      if (event.key !== 'Backspace' || event.defaultPrevented) return
      if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return
      if (isEditable(event.target) || !canGoBack) return
      // Do not navigate away behind an open modal dialog
      if (document.querySelector('dialog[open]')) return

      event.preventDefault()
      void navigate(-1)
    }

    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [navigate, canGoBack])
}
