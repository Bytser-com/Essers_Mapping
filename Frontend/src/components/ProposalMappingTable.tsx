import { useState } from "react";
import { useTranslation } from "../i18n";
import type { Mapping } from "../types/proposal";

type ConfidenceProps = {
  value: number | null;
};

// Shown instead of the source field when the AI found no source for this target field
const REVIEW_REQUIRED = "REVIEW_REQUIRED";

const thClass =
  "px-3 py-2.5 first:pl-4 last:pr-4 text-left font-bold text-[11px] tracking-[0.06em] uppercase text-grey select-none";
const tdClass = "px-3 py-[13px] first:pl-4 last:pr-4 align-middle text-[13px]";

function Confidence({ value }: Readonly<ConfidenceProps>) {
  const { t } = useTranslation();
  if (value === null || value === undefined) {
    return <span className="text-grey text-xs">—</span>;
  }

  // Color-coded certainty: >= 80% anthracite/bold, 50-79% mid-grey, < 50% red accent
  let barColor = "bg-anthracite";
  if (value < 50) {
    barColor = "bg-red";
  } else if (value < 80) {
    barColor = "bg-mid-grey";
  }

  return (
    <div className="flex items-center gap-2" title={t("proposalPage.confidenceTitle", { value })}>
      <span className="font-semibold text-xs tabular-nums w-8">{value}%</span>
      <span className="relative w-16 h-1.5 overflow-hidden rounded-[3px] bg-line-grey">
        <span className={`absolute inset-y-0 left-0 rounded-[3px] ${barColor}`} style={{ width: `${Math.min(100, Math.max(0, value))}%` }} />
      </span>
    </div>
  );
}

type ProposalMappingTableProps = {
  mappings: Mapping[];
  // Number of target fields without a source field; the filter button only shows when there are any
  reviewCount: number;
};

// "Inhoud van het voorstel": every proposed mapping (source → target field, certainty, comment),
// with a search field and a filter that shows only the fields that still need a source
export default function ProposalMappingTable({ mappings, reviewCount }: Readonly<ProposalMappingTableProps>) {
  const { t } = useTranslation();
  const [searchTerm, setSearchTerm] = useState("");
  const [filterMissingOnly, setFilterMissingOnly] = useState(false);

  // Search in source field, target field and comment (not case-sensitive)
  const filteredMappings = mappings.filter((mapping) => {
    if (filterMissingOnly && mapping.bronveld) {
      return false;
    }
    if (!searchTerm.trim()) {
      return true;
    }
    const q = searchTerm.toLowerCase();
    const sourceMatch = (mapping.bronveld || "").toLowerCase().includes(q);
    const targetMatch = (mapping.doelveld || "").toLowerCase().includes(q);
    const commentMatch = (mapping.opmerking || "").toLowerCase().includes(q);
    return sourceMatch || targetMatch || commentMatch;
  });

  return (
    <>
      <div className="flex flex-wrap items-center justify-between gap-3 pt-2">
        <h2 className="m-0 font-title text-base font-bold">{t("proposalPage.contentHeading")}</h2>

        <div className="flex flex-wrap items-center gap-2">
          {reviewCount > 0 && (
            <button
              type="button"
              className={`text-xs px-2.5 py-1.5 rounded-small font-medium border cursor-pointer transition-colors ${filterMissingOnly
                ? "bg-anthracite text-(--color-on-primary) border-anthracite"
                : "bg-surface text-anthracite border-line-grey hover:bg-background"
                }`}
              onClick={() => setFilterMissingOnly(!filterMissingOnly)}
              aria-pressed={filterMissingOnly}
            >
              {filterMissingOnly ? t("proposalPage.filterShowAll") : t("proposalPage.filterMissingOnly", { count: reviewCount })}
            </button>
          )}

          <input
            type="search"
            placeholder={t("proposalPage.searchPlaceholder")}
            value={searchTerm}
            onChange={(e) => setSearchTerm(e.target.value)}
            className="px-3 py-1.5 text-xs bg-surface border border-line-grey rounded-small text-anthracite placeholder:text-mid-grey focus:outline-none focus:border-anthracite w-56 sm:w-64"
            aria-label={t("proposalPage.searchAria")}
          />
        </div>
      </div>

      {/* Data Table */}
      <div className="overflow-x-auto border border-line-grey rounded-medium bg-surface">
        <table className="w-full table-fixed border-collapse">
          <colgroup>
            <col className="w-1/4 min-w-[200px]" />
            <col className="w-1/4 min-w-[200px]" />
            <col className="w-40" />
            <col className="w-auto min-w-[220px]" />
          </colgroup>
          <thead className="bg-background border-b border-line-grey">
            <tr>
              <th scope="col" className={thClass}>{t("proposalPage.colSourceField")}</th>
              <th scope="col" className={thClass}>{t("proposalPage.colTargetField")}</th>
              <th scope="col" className={thClass}>{t("proposalPage.colConfidence")}</th>
              <th scope="col" className={thClass}>{t("proposalPage.colComment")}</th>
            </tr>
          </thead>
          <tbody>
            {filteredMappings.length === 0 ? (
              <tr>
                <td colSpan={4} className="px-4 py-8 text-center text-xs text-grey">
                  {t("proposalPage.noMatchingFields")}
                </td>
              </tr>
            ) : (
              filteredMappings.map((mapping) => (
                <tr key={mapping.id} className="border-b border-line-grey last:border-b-0 hover:bg-background/40 transition-colors">
                  <td className={tdClass}>
                    {!mapping.bronveld ? (
                      <span className="status status--required">{REVIEW_REQUIRED}</span>
                    ) : (
                      <code className="font-mono text-xs px-1.5 py-0.5 rounded bg-background border border-line-grey text-anthracite break-all">
                        {mapping.bronveld}
                      </code>
                    )}
                  </td>
                  <td className={tdClass}>
                    <code className="font-mono text-xs text-anthracite font-medium break-all">
                      {mapping.doelveld}
                    </code>
                  </td>
                  <td className={tdClass}>
                    <Confidence value={mapping.zekerheid} />
                  </td>
                  <td className={`${tdClass} text-grey text-xs break-words`}>
                    {mapping.opmerking || "—"}
                  </td>
                </tr>
              ))
            )}
          </tbody>
        </table>
      </div>
    </>
  );
}
