import * as React from "react";
import { useTranslation } from "react-i18next";
import { BrushCleaning, EllipsisVertical } from "lucide-react";
import { Button } from "~/components/ui/button";
import { DropdownMenuItem, DropdownMenuSeparator } from "~/components/ui/dropdown-menu";
import { Sheet, SheetContent, SheetHeader, SheetTitle } from "~/components/ui/sheet";
import { Textarea } from "~/components/ui/textarea";
import { Maintenance } from "./maintenance";
import api from "~/services/api";
import type { ConversationDto, MessageContextStatus, MessageDto } from "~/types";

type Page = {
  id?: string;
  index?: number;
  handoff?: string;
  mode?: "summary" | "protect" | "trim" | "exclude";
};
type Status = MessageContextStatus | null | undefined;
type Action =
  | "PIN_BODY"
  | "UNPIN_BODY"
  | "PIN_TOOL"
  | "UNPIN_TOOL"
  | "PIN_ALL"
  | "UNPIN_ALL"
  | "NEXT"
  | "CANCEL_NEXT"
  | "READ"
  | "TRIM"
  | "RESTORE"
  | "SUMMARY"
  | "PREVIEW"
  | "EXCLUDE"
  | "INCLUDE";
const Open = React.createContext<{ open: (page: Page) => void; busy: boolean } | null>(null);
export const MessageContext = React.createContext<Status>(null);

function useText() {
  const { t } = useTranslation("message");
  return (key: string, options?: { count: number }) => t(`context.${key}`, options);
}

function labels(s: MessageContextStatus, tr: (key: string) => string) {
  if (s.excluded) return [tr("excluded")];
  const items: string[] = [];
  const pinned = s.tools.filter((tool) => tool.pinned).length;
  const whole = s.whole && pinned > 0;
  if (s.bodyPinned) items.push(tr(whole ? "whole" : "bodyPin"));
  if (!whole && pinned) items.push(`${tr("toolPin")} ${pinned}/${s.tools.length}`);
  if (s.body === "SUMMARY") items.push(tr("summary"));
  if (s.coveredCount) items.push(tr(s.coveredCount === s.total ? "covered" : "partial"));
  const count = s.tools.filter((tool) => tool.representation === "REFERENCE").length;
  if (count) items.push(`${tr("trimmed")} ${count}/${s.tools.length}`);
  if (s.temporary) items.push(tr("once"));
  return items;
}

export function ContextLabel({ status, message }: { status: Status; message: MessageDto }) {
  const controls = React.useContext(Open);
  const tr = useText();
  const items = status ? labels(status, tr) : [];
  if (status?.origin === "AUTHORED") items.unshift(tr("authored"));
  else if (status?.origin === "DELEGATED" || (!status?.origin && status?.delegated))
    items.unshift(tr("debug"));
  if (!items.length) return null;
  return (
    <button
      type="button"
      className={`max-w-full truncate text-xs text-muted-foreground ${message.role === "USER" ? "self-end" : "self-start"}`}
      title={items.join(" · ")}
      aria-label={items.join(" · ")}
      onClick={() => controls?.open({ id: message.id })}
    >
      {items.slice(0, 2).join(" · ")}
      {items.length > 2 && ` +${items.length - 2}`}
    </button>
  );
}

export function ContextMenu({ status }: { status: Status }) {
  const controls = React.useContext(Open);
  const tr = useText();
  if (!status || !controls) return null;
  const id = status.messageId;
  return (
    <>
      <DropdownMenuSeparator />
      {!controls.busy && status.editable && (
        <>
          {status.actions.includes("PIN_ALL") && (
            <DropdownMenuItem onSelect={() => controls.open({ id, mode: "protect" })}>
              {tr("protect")}
            </DropdownMenuItem>
          )}
          {status.actions.includes("PREVIEW") && (
            <DropdownMenuItem onSelect={() => controls.open({ id, mode: "summary" })}>
              {tr("compress")}
            </DropdownMenuItem>
          )}
          {status.actions.includes("TRIM") && (
            <DropdownMenuItem onSelect={() => controls.open({ id, mode: "trim" })}>
              {tr("trimMessage")}
            </DropdownMenuItem>
          )}
          <DropdownMenuItem onSelect={() => controls.open({ id, mode: "exclude" })}>
            {tr(status.excluded ? "include" : "exclude")}
          </DropdownMenuItem>
        </>
      )}
      <DropdownMenuItem onSelect={() => controls.open({ id })}>{tr("detail")}</DropdownMenuItem>
      <DropdownMenuSeparator />
    </>
  );
}

export function ToolContextButton({ index }: { index: number }) {
  const controls = React.useContext(Open);
  const status = React.useContext(MessageContext);
  const tr = useText();
  if (!controls || !status?.tools.some((t) => t.index === index)) return null;
  return (
    <button
      className="absolute top-0 right-0 z-10 p-1"
      aria-label={tr("detail")}
      onClick={() => controls.open({ id: status.messageId, index })}
    >
      <EllipsisVertical className="size-4" />
    </button>
  );
}

export function ContextSettings() {
  const controls = React.useContext(Open);
  const tr = useText();
  return (
    <Button size="sm" variant="ghost" onClick={() => controls?.open({})}>
      <BrushCleaning className="size-4" />
      {tr("title")}
    </Button>
  );
}

export function ContextHost({
  conversation,
  children,
}: {
  conversation?: ConversationDto | null;
  children: React.ReactNode;
}) {
  const [page, setPage] = React.useState<Page | null>(null);
  const busy = Boolean(conversation?.isGenerating);
  const control = React.useMemo(() => ({ open: setPage, busy }), [busy]);
  return (
    <Open.Provider value={control}>
      {children}
      {page && conversation && (
        <Sheet open onOpenChange={(open) => !open && setPage(null)}>
          <SheetContent className="overflow-y-auto sm:max-w-xl">
            <ContextPanel
              key={JSON.stringify(page)}
              conversation={conversation}
              page={page}
              close={() => setPage(null)}
              open={setPage}
            />
          </SheetContent>
        </Sheet>
      )}
    </Open.Provider>
  );
}

function ContextPanel({
  conversation: c,
  page,
  close,
  open,
}: {
  conversation: ConversationDto;
  page: Page;
  close: () => void;
  open: (page: Page) => void;
}) {
  const tr = useText();
  const base = `conversations/${c.id}`;
  const statuses = c.messages.flatMap((node) => (node.contextStatus ? [node.contextStatus] : []));
  const status = statuses.find((s) => s.messageId === page.id);
  const handoff = c.handoffs?.find((h) => h.id === page.handoff);
  const tool = status?.tools.find((t) => t.index === page.index);
  const [initialPolicy] = React.useState(c.contextPolicy);
  const [policy, setPolicy] = React.useState(initialPolicy);
  const [draft, setDraft] = React.useState(handoff?.handoff ?? status?.summary ?? "");
  const [focus, setFocus] = React.useState("");
  const [trimTools, setTrimTools] = React.useState(
    !status?.summary && !!status?.actions.includes("TRIM"),
  );
  const [output, setOutput] = React.useState("");
  const [offset, setOffset] = React.useState<number | null>(0);
  const [error, setError] = React.useState("");
  const [running, setRunning] = React.useState(false);
  const [version] = React.useState(status?.version);
  const [original] = React.useState(handoff?.version);
  const stale = status?.version !== version || handoff?.version !== original;
  const disabled = running || c.isGenerating || stale || status?.editable === false;
  const controller = React.useRef<AbortController | null>(null);
  React.useEffect(() => () => controller.current?.abort(), []);
  async function run(work: () => Promise<void>) {
    setRunning(true);
    setError("");
    try {
      await work();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setRunning(false);
    }
  }
  function command(action: Action) {
    if (!status) return;
    return run(async () => {
      controller.current = new AbortController();
      const response = await api.post<{ text: string; nextOffset: number | null }>(
        `${base}/context`,
        {
          messageId: status.messageId,
          version,
          action,
          index: page.index ?? -1,
          trimTools,
          text: action === "PREVIEW" ? focus : draft,
          offset: offset ?? 0,
        },
        { timeout: 180000, signal: controller.current.signal },
      );
      if (action === "READ") {
        setOutput(response.text);
        setOffset(response.nextOffset);
      } else if (action === "PREVIEW") setDraft(response.text);
      else close();
    });
  }
  const action = (key: string, name: Action) => (
    <Button
      variant="outline"
      disabled={name === "READ" ? running : disabled}
      onClick={() => command(name)}
    >
      {tr(key)}
    </Button>
  );
  const impact =
    handoff &&
    `${tr("impact")} ${handoff.messages} / ${handoff.units} · ${tr("invalidate")} ${handoff.descendants}`;
  function revise(text: string | null) {
    if (!handoff || !window.confirm(`${tr(text == null ? "delete" : "save")}?\n${impact}`)) return;
    return run(async () => {
      await api.post(`${base}/checkpoints/${handoff.id}`, { text, version: original });
      close();
    });
  }
  const ascii = draft.match(/[\x00-\x7F]/g)?.length ?? 0;
  const estimate = draft.length - ascii + Math.ceil(ascii / 4);
  const protectedItems = statuses.filter((s) => s.protected);
  return (
    <>
      <SheetHeader>
        <SheetTitle>{tr(page.id ? "detail" : "title")}</SheetTitle>
      </SheetHeader>
      <div className="flex flex-col gap-3 px-5 pb-6 text-sm break-words">
        {(page.handoff || page.id) && (
          <Button variant="ghost" onClick={() => open({})}>
            {tr("manage")}
          </Button>
        )}
        {running && <progress className="w-full" />}
        {error && (
          <p role="alert" className="text-destructive">
            {error}
          </p>
        )}
        {(stale || c.isGenerating || status?.editable === false) && <p>{tr("busy")}</p>}
        {page.mode === "exclude" && status ? (
          <>
            <h3>{tr(status.excluded ? "includeTitle" : "excludeTitle")}</h3>
            <p>{tr(status.excluded ? "includeDescription" : "excludeDescription")}</p>
            {!status.excluded && status.exclusionHandoffs > 0 && (
              <p>{tr("excludeHandoffs", { count: status.exclusionHandoffs })}</p>
            )}
            {!status.excluded &&
              (status.protected || status.temporary) && <p>{tr("excludeProtection")}</p>}
            {action(
              status.excluded ? "include" : "exclude",
              status.actions.includes("INCLUDE") ? "INCLUDE" : "EXCLUDE",
            )}
          </>
        ) : handoff ? (
          <>
            <p>{impact}</p>
            <p>
              {handoff.inputTokens ?? "—"} → {handoff.outputTokens ?? "—"} tokens ·{" "}
              {handoff.durationMs ?? "—"} ms
            </p>
            {handoff.parentId && (
              <Button variant="ghost" onClick={() => open({ handoff: handoff.parentId! })}>
                {tr("parent")}
              </Button>
            )}
            <Textarea
              className="min-h-52"
              value={draft}
              onChange={(e) => setDraft(e.target.value)}
            />
            <Button disabled={disabled || !draft.trim()} onClick={() => revise(draft)}>
              {tr("save")}
            </Button>
            <Button variant="destructive" disabled={disabled} onClick={() => revise(null)}>
              {tr("delete")}
            </Button>
          </>
        ) : status && tool ? (
          <>
            <h3>
              {tool.name} · {tr(tool.representation)} · {tool.tokens} tokens
            </h3>
            <p>{tool.facts}</p>
            {offset != null && action(offset ? "more" : "read", "READ")}
            {output && <pre className="max-h-72 overflow-auto whitespace-pre-wrap">{output}</pre>}
            {status.toolActions[tool.index]?.includes("TRIM") && action("trim", "TRIM")}
            {status.toolActions[tool.index]?.includes("NEXT") &&
              (tool.temporary ? action("cancelNext", "CANCEL_NEXT") : action("next", "NEXT"))}
            {status.toolActions[tool.index]?.includes("PIN_TOOL") &&
              (tool.pinned ? action("unpin", "UNPIN_TOOL") : action("pinTool", "PIN_TOOL"))}
          </>
        ) : status ? (
          <>
            <p>{labels(status, tr).join(" · ") || tr("normal")}</p>
            {status.editable && (
              <Button
                variant="outline"
                disabled={disabled}
                onClick={() => open({ id: status.messageId, mode: "exclude" })}
              >
                {tr(status.excluded ? "include" : "exclude")}
              </Button>
            )}
            <p>
              {tr("body")} · {tr(status.body)} · {status.bodyTokens} tokens · {tr("tools")}{" "}
              {status.tools.reduce((total, tool) => total + tool.tokens, 0)} tokens
            </p>
            {status.handoffId && (
              <Button onClick={() => open({ handoff: status.handoffId! })}>{tr("view")}</Button>
            )}
            {status.firstId && status.firstId !== status.handoffId && (
              <Button variant="ghost" onClick={() => open({ handoff: status.firstId! })}>
                {tr("first")}
              </Button>
            )}
            {page.mode === "summary" && status.actions.includes("PREVIEW") ? (
              <>
                <Textarea
                  placeholder={tr("focus")}
                  value={focus}
                  onChange={(e) => setFocus(e.target.value)}
                />
                {status.actions.includes("TRIM") && (
                  <label>
                    <input
                      type="checkbox"
                      checked={trimTools}
                      onChange={(e) => setTrimTools(e.target.checked)}
                    />{" "}
                    {tr("alsoTrim")}
                  </label>
                )}
                <p>{tr("previewCost")}</p>
                {action(draft ? "regenerate" : "generate", "PREVIEW")}
                <Textarea
                  value={draft}
                  placeholder={tr("preview")}
                  onChange={(e) => setDraft(e.target.value)}
                />
                {draft.trim() && (
                  <>
                    <p>
                      ≈ {estimate} tokens · Δ {estimate - status.bodyTokens}
                    </p>
                    {action(estimate >= status.bodyTokens ? "force" : "apply", "SUMMARY")}
                  </>
                )}
              </>
            ) : (
              <>
                {status.excluded && <p>{tr("excludeDescription")}</p>}
                {status.actions.includes("PIN_BODY") &&
                  (status.bodyPinned
                    ? action("unpinBody", "UNPIN_BODY")
                    : action("protectBody", "PIN_BODY"))}
                {status.actions.includes("PIN_ALL") && status.tools.length > 0 && action("pinAll", "PIN_ALL")}
                {status.protected && status.actions.includes("UNPIN_ALL") && action("unpinAll", "UNPIN_ALL")}
                {status.actions.includes("TRIM") && action("trimMessage", "TRIM")}
                {status.summary && (
                  <p className="whitespace-pre-wrap">
                    {status.summaryTokens} tokens · {status.summary}
                  </p>
                )}
                {status.actions.includes("PREVIEW") && (
                  <Button
                    disabled={disabled}
                    onClick={() => open({ id: status.messageId, mode: "summary" })}
                  >
                    {tr(status.summary ? "edit" : "compress")}
                  </Button>
                )}
                {status.canRestore && action("restore", "RESTORE")}
                {status.temporary && status.actions.includes("CANCEL_NEXT") && action("cancelNext", "CANCEL_NEXT")}
                {status.tools.map((t) => (
                  <Button
                    key={t.index}
                    variant="secondary"
                    className="h-auto whitespace-normal"
                    onClick={() => open({ id: status.messageId, index: t.index })}
                  >
                    {t.index + 1}. {t.name} · {tr(t.representation)} {t.pinned && tr("toolPin")}{" "}
                    {t.temporary && tr("once")}
                  </Button>
                ))}
              </>
            )}
          </>
        ) : page.id || page.handoff ? (
          <p>{tr("busy")}</p>
        ) : (
          <>
            {policy && (
              <>
                <label>
                  {tr("auto")}{" "}
                  <select
                    value={!policy.enabled ? "off" : policy.allowHandoff ? "autoPaid" : "autoLocal"}
                    onChange={(e) => setPolicy({
                      ...policy,
                      enabled: e.target.value !== "off",
                      allowHandoff: e.target.value === "autoPaid",
                    })}
                  >
                    {["off", "autoLocal", "autoPaid"].map((mode) => (
                      <option key={mode} value={mode}>{tr(mode)}</option>
                    ))}
                  </select>
                </label>
                <label>
                  {tr("threshold")}{" "}
                  <input
                    className="w-28 rounded border p-1"
                    type="number"
                    value={policy.triggerTokens}
                    onChange={(e) =>
                      setPolicy({ ...policy, triggerTokens: Number(e.target.value) })
                    }
                  />
                </label>
                {policy.triggerTokens > 0 && (
                  <>
                    <label>
                      {tr("targetPercent")}{" "}
                      <select value={policy.targetPercent} onChange={(e) =>
                        setPolicy({ ...policy, targetPercent: Number(e.target.value) })
                      }>
                        {[60, 70, 75, 80, 90, 95].map((n) => <option key={n} value={n}>{n}%</option>)}
                      </select>
                    </label>
                    <label>
                      {tr("expansionPercent")}{" "}
                      <select value={policy.expansionPercent} onChange={(e) =>
                        setPolicy({ ...policy, expansionPercent: Number(e.target.value) })
                      }>
                        {[0, 10, 25, 50, 66].map((n) => (
                          <option key={n} value={n}>{n === 0 ? tr("adaptive") : `${n}%`}</option>
                        ))}
                      </select>
                    </label>
                  </>
                )}
                <label>
                  {tr("strict")}{" "}
                  <input
                    type="number"
                    min={1}
                    className="w-28 rounded border p-1"
                    value={policy.strictInputTokens ?? ""}
                    onChange={(e) =>
                      setPolicy({
                        ...policy,
                        strictInputTokens: e.target.value ? Number(e.target.value) : null,
                      })
                    }
                  />
                </label>
                {(initialPolicy?.keepRecentAgentSteps ?? 0) > 0 && (
                  <label>
                    {tr("batches")}{" "}
                    <input
                      className="w-20 rounded border p-1"
                      type="number"
                      min={1}
                      value={policy.keepRecentAgentSteps}
                      onChange={(e) =>
                        setPolicy({ ...policy, keepRecentAgentSteps: Number(e.target.value) })
                      }
                    />
                  </label>
                )}
                <Button
                  disabled={
                    disabled ||
                    ((initialPolicy?.keepRecentAgentSteps ?? 0) > 0 &&
                      policy.keepRecentAgentSteps < 1)
                  }
                  onClick={() =>
                    run(async () => {
                      const updates = Object.entries(policy).filter(
                        ([field, value]) =>
                          value !== initialPolicy?.[field as keyof typeof policy],
                      );
                      if (updates.length) {
                        const patch = Object.fromEntries(updates);
                        if ("enabled" in patch || "allowHandoff" in patch) {
                          patch.enabled = policy.enabled;
                          patch.allowHandoff = policy.allowHandoff;
                        }
                        await api.post(`${base}/context-policy`, patch);
                      }
                      close();
                    })
                  }
                >
                  {tr("save")}
                </Button>
              </>
            )}
            <Maintenance key={base} base={base} disabled={!!disabled} close={close} />
            <h3>
              {tr("protected")} · {protectedItems.length}
            </h3>
            {protectedItems.map((s) => (
              <Button key={s.messageId} variant="outline" onClick={() => open({ id: s.messageId })}>
                #{statuses.indexOf(s) + 1} · {labels(s, tr).join(" · ")}
              </Button>
            ))}
            <h3>{tr("records")}</h3>
            {c.maintenanceFollowUp && (
              <p>
                {tr("followUp")}: {c.maintenanceFollowUp.cacheRead ?? "—"} /{" "}
                {c.maintenanceFollowUp.historyReads ?? "—"}
              </p>
            )}
            {c.handoffs
              ?.slice()
              .reverse()
              .map((h, i) => (
                <Button key={h.id} variant="secondary" onClick={() => open({ handoff: h.id })}>
                  {i === 0 && tr("current")}{" "}
                  {h.automatic === null ? "—" : tr(h.automatic ? "automatic" : "manual")} ·{" "}
                  {h.messages} · {h.createdAt && new Date(h.createdAt).toLocaleString()}
                </Button>
              ))}
            {c.maintenance
              ?.slice()
              .reverse()
              .map((r, i) => (
                <p key={i} className="text-xs">
                  {r.manualIntent && `${tr(r.manualIntent)} · `}
                  {r.reason} · {r.result} · {r.elapsedMs} ms
                  {` · ${tr("summaryCalls")} ${r.summaryCalls ?? "—"}`}
                  {r.indexed != null && ` · ${tr("indexed")} ${r.indexed}`}
                  {r.folded != null && ` · ${tr("folded")} ${r.folded}`}
                  {r.shortfall != null && ` · ${tr("goal")} ${r.target}`}
                  <br />
                  {r.before} → {r.afterTrim} → {r.after} tokens · {tr("trimmed")} {r.trimmed} ·{" "}
                  {tr("protected")} {r.protectedCount} · {tr("estimate")}{" "}
                  {r.estimatedNetTokens ?? "—"} · {tr("net")} {r.before - r.after} tokens
                  {!!r.shortfall && ` · ${tr("shortfall")} ${r.shortfall}`}
                </p>
              ))}
          </>
        )}
      </div>
    </>
  );
}
