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
    intent: "SMART",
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
    const confirmModel = options.intent === "SMART" && plan.requiresModel;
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
            ...(field === "intent" && { focus: undefined }),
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
        setOpen(e.currentTarget.open);
        setPlan(undefined);
      }}
    >
      <summary className="cursor-pointer">{tr("bulk")}</summary>
      <fieldset disabled={disabled || running} className="mt-3 flex flex-col gap-3 text-sm">
        {choice("intent", ["SMART", "TRIM_ONLY", "HANDOFF"])}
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
        {choice("goal", ["AUTO", "RELEASE", "SIZE", "MAX"])}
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
        <label>
          <input
            type="checkbox"
            checked={options.protectActive ?? true}
            onChange={(e) => patch({ protectActive: e.target.checked })}
          />{" "}
          {tr("protectActive")}
        </label>
        <label>
          <input
            type="checkbox"
            checked={options.includeAttachments ?? false}
            onChange={(e) => patch({ includeAttachments: e.target.checked })}
          />{" "}
          {tr("includeAttachments")}
        </label>
        <details>
          <summary>
            {tr("extraProtect")} ({options.protect.length})
          </summary>
          <div className="flex max-h-36 flex-wrap gap-2 overflow-auto py-1">
            {rows.map((row) => (
              <label key={row.messageId}>
                <input
                  type="checkbox"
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
        {options.intent !== "TRIM_ONLY" && (
          <Textarea
            placeholder={tr("focus")}
            value={options.focus ?? ""}
            maxLength={4096}
            onChange={(e) => patch({ focus: e.target.value })}
          />
        )}
        {error && <p role="alert">{error}</p>}
        {plan && (
          <div className="bg-muted space-y-1 rounded p-3" aria-live="polite">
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
                .filter(([key]) => !["HANDOFF", "TRIM"].includes(key))
                .map(([key, n]) => `${tr(`kept.${key}`)} ${n}`)
                .join(" · ")}
            </p>
            {!!plan.shortfall && (
              <p>
                {tr("shortfall")} {plan.shortfall} tokens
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
