import * as React from "react";
import { useTranslation } from "react-i18next";
import { Button } from "~/components/ui/button";
import { Textarea } from "~/components/ui/textarea";
import api from "~/services/api";
import type { MaintenanceOptions, MaintenancePreview } from "~/types";

export function Maintenance({
  base,
  disabled,
  close,
}: {
  base: string;
  disabled: boolean;
  close: () => void;
}) {
  const { t } = useTranslation("message");
  const tr = (key: string) => t(`context.${key}`);
  const [open, setOpen] = React.useState(false);
  const [options, setOptions] = React.useState<MaintenanceOptions>({
    intent: "CLEAN_TOOLS",
    scope: "AUTO",
    goal: "AUTO",
    protect: [],
  });
  const [plan, setPlan] = React.useState<MaintenancePreview>();
  const [rows, setRows] = React.useState<MaintenancePreview["rows"]>([]);
  const [error, setError] = React.useState("");
  const [running, setRunning] = React.useState(false);
  const needsMessage = options.scope !== "AUTO" && options.scope !== "ALL";
  const needsAmount = options.goal === "SIZE" || options.goal === "RELEASE";
  const valid =
    (!needsMessage || !!options.messageId) &&
    (!needsAmount || !!options.tokens) &&
    (options.scope !== "BATCHES" || !!options.throughParts);
  const patch = (changes: Partial<MaintenanceOptions>) => {
    setPlan(undefined);
    setError("");
    setOptions({ ...options, ...changes });
  };
  React.useEffect(() => {
    if (!open || running || disabled) return;
    // The service also supplies eligible anchors and batch cuts while a range is being edited.
    const query = valid ? options : { intent: "TRIM_ONLY", keepSteps: options.keepSteps };
    const controller = new AbortController();
    const { signal } = controller;
    const timer = setTimeout(async () => {
      try {
        const result = await api.post<MaintenancePreview>(`${base}/maintenance/preview`, query, {
          signal,
        });
        if (!signal.aborted) {
          setError("");
          setPlan(valid ? result : undefined);
          setRows(result.rows);
        }
      } catch (e) {
        if (!signal.aborted) setError(String(e));
      }
    }, 240);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [base, open, options, valid, disabled, running]);
  async function apply() {
    if (!plan) return;
    const confirmModel = plan.requiresModel;
    if (confirmModel && !window.confirm(tr("confirmModel"))) return;
    setError("");
    setRunning(true);
    try {
      await api.post(`${base}/maintenance`, { options, version: plan.version, confirmModel });
      close();
    } catch (e) {
      setError(String(e));
      setPlan(undefined);
    } finally {
      setRunning(false);
    }
  }
  const local = options.intent === "CLEAN_TOOLS" || !!options.toolsOnly;
  const toggle = (
    field:
      | "toolsOnly"
      | "moveCompleted"
      | "includeActivated"
      | "includeRecent"
      | "includeAttachments",
  ) => (
    <label>
      <input
        type="checkbox"
        checked={!!options[field]}
        onChange={(e) =>
          patch({
            [field]: e.target.checked,
            ...(field === "moveCompleted" && { includeActivated: undefined }),
            ...(field === "toolsOnly" && {
              includeRecent: undefined,
              includeAttachments: undefined,
              focus: undefined,
            }),
          })
        }
      />{" "}
      {tr(field)}
    </label>
  );
  const selected = rows.find((row) => row.messageId === options.messageId);
  const targets = rows.filter((row) =>
    options.scope === "PHASE" ? row.phase : options.scope !== "BATCHES" || row.cuts.length,
  );
  const choice = (field: "intent" | "scope" | "goal", values: string[]) => (
    <label>
      {tr(field)}{" "}
      <select
        className="bg-background rounded border p-1"
        value={options[field]}
        onChange={(e) =>
          patch({
            [field]: e.target.value,
            ...(field === "scope" && { messageId: undefined, throughParts: undefined }),
            ...(field === "goal" && { tokens: undefined }),
            ...(field === "intent" && {
              goal: e.target.value === "TARGET" ? "SIZE" : "AUTO",
              tokens: undefined,
              focus: undefined,
              includeAttachments: undefined,
              toolsOnly: undefined,
              includeRecent: undefined,
              moveCompleted: undefined,
              includeActivated: undefined,
            }),
          })
        }
      >
        {values.map((value) => (
          <option key={value} value={value}>
            {tr(value)}
          </option>
        ))}
      </select>
    </label>
  );
  return (
    <details
      onToggle={(e) => {
        if (e.target !== e.currentTarget) return;
        setOpen(e.currentTarget.open);
        setPlan(undefined);
      }}
    >
      <summary className="cursor-pointer">{tr("bulk")}</summary>
      <fieldset disabled={disabled || running} className="mt-3 flex flex-col gap-3 text-sm">
        {choice("intent", ["CLEAN_TOOLS", "FINISHED", "TARGET"])}
        {options.intent === "CLEAN_TOOLS" && (
          <>
            <p>{tr("preserveText")}</p>
            {toggle("moveCompleted")}
            {options.moveCompleted && toggle("includeActivated")}
          </>
        )}
        {options.intent === "TARGET" && (
          <>
            {choice("goal", ["SIZE", "RELEASE"])}
            {toggle("toolsOnly")}
          </>
        )}
        {!local && (
          <>
            {toggle("includeRecent")}
            {toggle("includeAttachments")}
          </>
        )}
        {choice("scope", ["AUTO", "ALL", "BEFORE", "MESSAGE", "PHASE", "BATCHES"])}
        {needsMessage && (
          <select
            className="bg-background rounded border p-1"
            value={options.messageId ?? ""}
            onChange={(e) => patch({ messageId: e.target.value, throughParts: undefined })}
          >
            <option value="" disabled>
              {targets.length ? tr("chooseMessage") : tr("noBoundary")}
            </option>
            {targets.map((row) => (
              <option key={row.messageId} value={row.messageId}>
                #{row.number}
              </option>
            ))}
          </select>
        )}
        {options.scope === "BATCHES" && selected && (
          <select
            className="bg-background rounded border p-1"
            value={options.throughParts ?? ""}
            onChange={(e) => patch({ throughParts: Number(e.target.value) })}
          >
            <option value="" disabled>
              {tr("BATCHES")}
            </option>
            {selected.cuts.map((cut) => (
              <option key={cut} value={cut}>
                {tr("throughParts")} {cut}
              </option>
            ))}
          </select>
        )}
        {([...(needsAmount ? ["tokens" as const] : []), "keepTurns", "keepSteps"] as const).map(
          (field) => (
            <label key={field}>
              {tr(field)}{" "}
              <input
                type="number"
                min={field === "keepTurns" ? 0 : 1}
                max={field === "tokens" ? 2147483647 : 1000}
                className="w-28 rounded border p-1"
                placeholder={field === "tokens" ? "" : tr("AUTO")}
                value={options[field] ?? ""}
                onChange={(e) =>
                  patch({ [field]: e.target.value ? Number(e.target.value) : undefined })
                }
              />
            </label>
          ),
        )}
        <details>
          <summary>
            {tr("extraProtect")} ({options.protect.length})
          </summary>
          {!!options.protect.length && (
            <Button type="button" size="sm" variant="ghost" onClick={() => patch({ protect: [] })}>
              {tr("clearExceptions")}
            </Button>
          )}
          <div className="flex max-h-36 flex-wrap gap-2 overflow-auto py-1">
            {rows.map((row) => (
              <label key={row.messageId}>
                <input
                  type="checkbox"
                  disabled={
                    !options.protect.includes(row.messageId) && options.protect.length >= 100
                  }
                  checked={options.protect.includes(row.messageId)}
                  onChange={(e) =>
                    patch({
                      protect: e.target.checked
                        ? [...options.protect, row.messageId]
                        : options.protect.filter((id) => id !== row.messageId),
                    })
                  }
                />{" "}
                #{row.number}
              </label>
            ))}
          </div>
        </details>
        {!local && (
          <Textarea
            placeholder={tr("focus")}
            value={options.focus ?? ""}
            maxLength={4096}
            onChange={(e) => patch({ focus: e.target.value })}
          />
        )}
        {error && <p role="alert">{error}</p>}
        {plan && (
          <div className="bg-muted space-y-2 rounded p-3" aria-live="polite">
            <p className="font-medium">
              {tr("historyOnly")} · {plan.before} → {plan.before - plan.estimatedNetTokens} tokens
              {plan.target != null && ` · ${tr("goal")} ${plan.target}`}
            </p>
            {plan.lastDeferred && (
              <p>
                {tr("lastDeferred")}: {tr(`why.${plan.lastDeferred}`)}
              </p>
            )}
            {plan.feedback && (
              <p>
                {tr("recentHits")} {plan.feedback.preference} / {plan.feedback.percent}% ·{" "}
                {tr("trusted")} {plan.feedback.trusted}/{plan.feedback.samples} · {tr("hits")}{" "}
                {plan.feedback.trusted ? plan.feedback.hits : "—"}
              </p>
            )}
            {plan.tools && (
              <>
                <p>
                  {tr("working")} {plan.tools.working} · {tr("activated")} {plan.tools.activated} (≈{" "}
                  {plan.tools.activatedTokens} tokens) · {tr("mandatory")} {plan.tools.mandatory} ·{" "}
                  {tr("otherTools")} {plan.tools.other}
                </p>
                <p>
                  {tr("releasable")} ≈ {plan.tools.releasable} tokens · {tr("indexed")}{" "}
                  {plan.indexedCalls} · {tr("fallback")} {plan.tools.fallback}
                </p>
                <p>
                  {tr("residual")} ≈ {plan.tools.arguments} / {plan.tools.results} /{" "}
                  {plan.tools.references} tokens
                </p>
                <p>{tr(plan.readBack ? "readBack" : "manualRestore")}</p>
                <details>
                  <summary className="cursor-pointer">{tr("toolRows")}</summary>
                  <div className="max-h-40 overflow-auto">
                    {plan.rows
                      .filter(
                        (row) =>
                          row.references ||
                          row.folded ||
                          row.indexed ||
                          Object.keys(row.retainedTools).length,
                      )
                      .map((row) => (
                        <p key={row.messageId}>
                          #{row.number} · {row.references} / {row.folded} / {row.indexed}{" "}
                          {Object.entries(row.retainedTools)
                            .map(([key, n]) => `${tr(`kept.${key}`)} ${n}`)
                            .join(" · ")}
                        </p>
                      ))}
                  </div>
                </details>
              </>
            )}
            <p>
              {tr(`why.${plan.reason}`)} · {tr("estimate")} {plan.estimatedNetTokens} /{" "}
              {plan.before} tokens
            </p>
            <p>
              {tr("trimmed")} {plan.counts.TRIM ?? 0} ({tr("attachments")} {plan.attachments}) ·{" "}
              {tr("HANDOFF")} {plan.counts.HANDOFF ?? 0}
            </p>
            {plan.reused > 0 && (
              <p>
                {tr("reuseCount")} {plan.reused}
              </p>
            )}
            <p className="max-h-20 overflow-auto">
              {plan.rows
                .filter((row) => row.trim || row.handoff)
                .map((row) => `#${row.number}`)
                .join(" · ")}
            </p>
            <p>
              {tr("retained")}{" "}
              {Object.entries(plan.counts)
                .filter(([key]) => !["HANDOFF", "TRIM", "REUSED"].includes(key))
                .map(([key, n]) => `${tr(`kept.${key}`)} ${n}`)
                .join(" · ")}
            </p>
            {!!plan.shortfall && (
              <p>
                {tr("shortfall")} {plan.shortfall} tokens{" "}
                {plan.limitation && tr(`why.${plan.limitation}`)}
              </p>
            )}
            <p>
              {plan.requiresModel ? `${tr("paid")} ≈ ${plan.summaryInput} tokens` : tr("local")}
            </p>
          </div>
        )}
        <Button disabled={!plan?.canApply} onClick={apply}>
          {tr(plan?.requiresModel ? "applyPaid" : "apply")}
        </Button>
      </fieldset>
    </details>
  );
}
