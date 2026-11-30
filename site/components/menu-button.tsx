'use client'

import { usePathname } from 'next/navigation'
import { useEffect, useRef, useState } from 'react'

/**
 * The menu button of a narrow screen: shows and hides the site's links, the
 * header's three and, in the documentation, the sidebar's (by the `menu-open`
 * class on the body), and hides them again on a new page. On a wide screen
 * they are always shown and the button is not. Escape closes the menu and gives
 * the focus back to the button; a link in it closes it, also one to this page.
 */
export function MenuButton(): React.ReactElement {
  const [open, setOpen] = useState(false)
  const button = useRef<HTMLButtonElement>(null)
  const pathname = usePathname()

  // A new page: the links have done their work
  useEffect(() => {
    setOpen(false)
  }, [pathname])

  useEffect(() => {
    document.body.classList.toggle('menu-open', open)
    if (!open) {
      return
    }
    const onKey = (event: KeyboardEvent): void => {
      if (event.key === 'Escape') {
        setOpen(false)
        button.current?.focus()
      }
    }
    const onClick = (event: MouseEvent): void => {
      if (event.target instanceof Element && event.target.closest('.header-nav a, .sidebar a')) {
        setOpen(false)
      }
    }
    document.addEventListener('keydown', onKey)
    document.addEventListener('click', onClick)
    return () => {
      document.removeEventListener('keydown', onKey)
      document.removeEventListener('click', onClick)
    }
  }, [open])

  return (
    <button
      ref={button}
      type="button"
      className="menu-button"
      aria-controls="header-nav site-nav"
      aria-expanded={open}
      aria-label={open ? 'Close the menu' : 'Open the menu'}
      onClick={() => setOpen((value) => !value)}
    >
      <svg viewBox="0 0 24 24" width="24" height="24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden="true">
        {open ? <path d="M6 6l12 12M18 6L6 18" /> : <path d="M4 7h16M4 12h16M4 17h16" />}
      </svg>
    </button>
  )
}
