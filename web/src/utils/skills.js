// Pure helpers for the Skills page (category display, shorthand splitting).

export const UNCATEGORIZED = '未分类'

/**
 * Split a "大类/子类" shorthand typed into the category field. Mirrors the backend
 * `Skill.splitCategory` rule (half- or full-width slash, first separator only).
 * When the category has no shorthand, both inputs are trimmed and returned as-is.
 */
export function splitCategoryShorthand(category, subcategory) {
  const rawCategory = typeof category === 'string' ? category.trim() : ''
  const rawSubcategory = typeof subcategory === 'string' ? subcategory.trim() : ''
  const slashIndex = rawCategory.search(/[/／]/)
  if (slashIndex < 0) {
    return { category: rawCategory, subcategory: rawSubcategory }
  }
  const head = rawCategory.slice(0, slashIndex).trim()
  const tail = rawCategory.slice(slashIndex + 1).trim()
  return {
    category: head,
    subcategory: tail || rawSubcategory
  }
}

/**
 * Display tokens for a skill's category / subcategory.
 * - Missing values normalize to "未分类" (rendered muted).
 * - Subcategory is omitted when it equals category or is "未分类", so
 *   "未分类 / 未分类" never repeats on the card.
 */
export function categoryTokens(skill) {
  const category = (skill?.category || '').trim() || UNCATEGORIZED
  const subcategory = (skill?.subcategory || '').trim() || UNCATEGORIZED
  const tokens = []
  tokens.push({ text: category, muted: category === UNCATEGORIZED })
  if (subcategory !== UNCATEGORIZED && subcategory !== category) {
    tokens.push({ text: subcategory, muted: false })
  }
  return tokens
}
