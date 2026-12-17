import iconError from "../assets/home/icon-error.svg";
import { problemCount, problemCountLabel, shownFindings } from "../services/aiReview";
import type { AiFinding, AiReview } from "../types/proposal";

function FindingText({ finding }: Readonly<{ finding: string | AiFinding }>) {
  // Reviews from before bug IT2627T06-339 only have a sentence per finding
  if (typeof finding === "string") {
    return <span className="font-medium">{finding}</span>;
  }
  return (
    <div className="flex flex-col gap-0.5 min-w-0">
      <span>
        {finding.field && (
          <code className="mr-1.5 font-mono text-[11px] text-grey break-all">{finding.field}</code>
        )}
        <span className="font-medium">{finding.problem}</span>
      </span>
      {finding.solution && (
        <span>
          <span className="font-bold">Oplossing: </span>
          {finding.solution}
        </span>
      )}
    </div>
  );
}

/**
 * Red notice on a proposal that was returned: why the AI rejected it, how many problems it found and,
 * per problem, the field, the problem and the solution.
 */
export default function AiRejectionNotice({ aiReview }: Readonly<{ aiReview: AiReview | null | undefined }>) {
  const findings = shownFindings(aiReview);
  const count = problemCount(aiReview);
  // New findings explain themselves; the summary only repeats them. Older reviews need the summary.
  const findingsExplainThemselves = findings.length > 0 && findings.every((finding) => typeof finding !== "string");
  const summary = aiReview?.summary
    || "Dit voorstel is afgekeurd door de AI-kwaliteitscontrole en teruggestuurd voor aanpassingen.";

  return (
    <div
      role="alert"
      className="flex flex-col gap-2.5 p-4 rounded-small border border-red/40 bg-red-light text-anthracite shadow-xs"
    >
      <div className="flex items-start gap-3">
        <img src={iconError} alt="" width={20} height={20} className="mt-0.5 shrink-0" />
        <div className="flex flex-col gap-0.5 flex-1">
          <h3 className="m-0 text-sm font-bold text-red">
            Voorstel afgekeurd door AI-controle
          </h3>
          {count > 0 && (
            <p className="m-0 text-[13px] font-semibold text-anthracite">{problemCountLabel(count)}</p>
          )}
          {!findingsExplainThemselves && (
            <p className="m-0 text-[13px] text-anthracite leading-relaxed">{summary}</p>
          )}
        </div>
      </div>

      {findings.length > 0 && (
        <ol className="flex flex-col m-0 ml-8 p-0 list-none rounded bg-surface/80 border border-red/25 divide-y divide-red/15">
          {findings.map((finding, idx) => (
            <li key={idx} className="flex items-start gap-2.5 px-3 py-2 text-xs text-anthracite leading-relaxed">
              <span className="inline-flex items-center justify-center size-4 rounded-full bg-red text-white text-[10px] font-bold shrink-0 mt-0.5">
                {idx + 1}
              </span>
              <FindingText finding={finding} />
            </li>
          ))}
        </ol>
      )}
      {count > findings.length && findings.length > 0 && (
        <span className="ml-8 text-xs text-grey">
          De eerste {findings.length} van de {count} problemen worden getoond.
        </span>
      )}
    </div>
  );
}
