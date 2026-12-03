function matchToken(text: string, token: string): boolean {
  if (!text) return false
  if (token.length === 1) {
    const escaped = token.replace(/[.*+?^${}()|[\]\\]/g, String.raw`\$&`)
    return new RegExp(String.raw`(?:^|\s|[^a-zA-Z0-9])${escaped}`, 'i').test(text)
  }
  return text.toLowerCase().includes(token)
}

/**
 * Filters items by a search query across multiple extracted text fields:
 * first tries a direct case-insensitive phrase match on any field;
 * otherwise requires every whitespace-separated token to match at least one field.
 */
export function filterBySearchQuery<T>(
  items: readonly T[] | null | undefined,
  searchTerm: string,
  getFields: (item: T) => string[],
): T[] {
  if (!items) return []
  const q = searchTerm.trim().toLowerCase()
  if (!q) return [...items]

  const phraseMatches = items.filter((item) =>
    getFields(item).some((field) => field.toLowerCase().includes(q)),
  )
  if (phraseMatches.length > 0) {
    return phraseMatches
  }

  const tokens = q.split(/\s+/).filter(Boolean)
  return items.filter((item) => {
    const fields = getFields(item)
    return tokens.every((token) => fields.some((field) => matchToken(field, token)))
  })
}
