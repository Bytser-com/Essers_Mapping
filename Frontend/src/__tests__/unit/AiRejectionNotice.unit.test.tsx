// Red notice on a returned proposal – bug IT2627T06-339: the analyst sees how many problems the AI
// found and, per problem, the field, the problem and the solution.
import { render, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import AiRejectionNotice from '../../components/AiRejectionNotice'
import { problemCount, problemCountLabel } from '../../services/aiReview'
import type { AiReview } from '../../types/proposal'

const REVIEW: AiReview = {
  decision: 'REJECTED',
  summary: 'Het voorstel bevat tegenstrijdige mappings.',
  findings: [
    '/Order/Header/OrderNumber: Rij 3: DIRECT-mapping zonder bronpad. Oplossing: Vul in rij 3 het bronpad in.',
    '/Order/Header/OrderNumber: Rij 4 en 5 mappen twee bronpaden. Oplossing: Verwijder rij 5.',
  ],
  issues: [
    {
      field: '/Order/Header/OrderNumber',
      problem: 'Rij 3: DIRECT-mapping zonder bronpad.',
      solution: 'Vul in rij 3 het bronpad in of zet het type op NOT_MAPPED.',
    },
    {
      field: '/Order/Header/OrderNumber',
      problem: 'Rij 4 en 5 mappen twee bronpaden op hetzelfde doelveld.',
      solution: 'Verwijder rij 5 of voeg een voorwaarde toe.',
    },
  ],
  finding_count: 2,
}

describe('AiRejectionNotice', () => {
  it('shows how many problems the AI found', () => {
    render(<AiRejectionNotice aiReview={REVIEW} />)

    const notice = screen.getByRole('alert')
    expect(within(notice).getByRole('heading', { name: 'Voorstel afgekeurd door AI-controle' })).toBeInTheDocument()
    expect(within(notice).getByText('2 problemen gevonden')).toBeInTheDocument()
  })

  it('leaves out the summary when the findings explain themselves', () => {
    render(<AiRejectionNotice aiReview={REVIEW} />)

    expect(screen.queryByText('Het voorstel bevat tegenstrijdige mappings.')).not.toBeInTheDocument()
  })

  it('shows the field, the problem and the solution of every finding', () => {
    render(<AiRejectionNotice aiReview={REVIEW} />)

    const items = screen.getAllByRole('listitem')
    expect(items).toHaveLength(2)
    expect(items[0]).toHaveTextContent('/Order/Header/OrderNumber')
    expect(items[0]).toHaveTextContent('Rij 3: DIRECT-mapping zonder bronpad.')
    expect(items[0]).toHaveTextContent('Oplossing: Vul in rij 3 het bronpad in of zet het type op NOT_MAPPED.')
    expect(items[1]).toHaveTextContent('Oplossing: Verwijder rij 5 of voeg een voorwaarde toe.')
  })

  it('shows the issues and not the sentences when a review has both', () => {
    render(<AiRejectionNotice aiReview={REVIEW} />)

    expect(screen.queryByText(/Oplossing: Vul in rij 3 het bronpad in\.$/)).not.toBeInTheDocument()
    expect(screen.getAllByRole('listitem')).toHaveLength(2)
  })

    it('says when not all problems are shown', () => {
    render(<AiRejectionNotice aiReview={{ ...REVIEW, finding_count: 12 }} />)

    expect(screen.getByText('12 problemen gevonden')).toBeInTheDocument()
    expect(screen.getByText('De eerste 2 van de 12 problemen worden getoond.')).toBeInTheDocument()
  })

  it('still shows older reviews that only have a sentence per finding', () => {
    render(<AiRejectionNotice aiReview={{ decision: 'REJECTED', summary: 'X', findings: ['INCOTERMS1 twee keer gemapt'] }} />)

    expect(screen.getByText('1 probleem gevonden')).toBeInTheDocument()
    expect(screen.getByText('X')).toBeInTheDocument()
    expect(screen.getByText('INCOTERMS1 twee keer gemapt')).toBeInTheDocument()
    expect(screen.queryByText(/Oplossing/)).not.toBeInTheDocument()
  })

  it('shows no count and the default text when the AI failed technically (no review)', () => {
    render(<AiRejectionNotice aiReview={null} />)

    expect(screen.queryByText(/gevonden$/)).not.toBeInTheDocument()
    expect(screen.getByText(/teruggestuurd voor aanpassingen/)).toBeInTheDocument()
    expect(screen.queryByRole('list')).not.toBeInTheDocument()
  })
})

describe('problemCount', () => {
  it('uses the count of the AI when it found more than were kept', () => {
    expect(problemCount({ findings: ['a'], finding_count: 4 })).toBe(4)
  })

  it('falls back to the stored findings', () => {
    expect(problemCount({ findings: ['a', 'b'] })).toBe(2)
    expect(problemCount({ findings: ['a', 'b'], finding_count: 1 })).toBe(2)
    expect(problemCount(undefined)).toBe(0)
  })

  it('writes 1 probleem and N problemen', () => {
    expect(problemCountLabel(1)).toBe('1 probleem gevonden')
    expect(problemCountLabel(3)).toBe('3 problemen gevonden')
  })
})
