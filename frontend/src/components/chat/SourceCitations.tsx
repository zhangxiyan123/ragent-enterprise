import * as React from "react";
import { BookOpen, ChevronDown, FileText, X } from "lucide-react";

import { SecurityLevelBadge } from "@/components/common/SecurityLevelBadge";
import { cn } from "@/lib/utils";
import type { SourceCitation } from "@/types";

interface SourceCitationsProps {
  sources?: SourceCitation[];
}

export const SourceCitations = React.memo(function SourceCitations({ sources }: SourceCitationsProps) {
  const [expanded, setExpanded] = React.useState(true);
  const [activeIndex, setActiveIndex] = React.useState<number | null>(null);

  if (!sources || sources.length === 0) {
    return null;
  }

  const activeSource = activeIndex !== null ? sources.find((s) => s.index === activeIndex) ?? null : null;

  return (
    <div className="mt-3 rounded-xl border border-slate-200/80 bg-slate-50/70 p-3">
      <button
        type="button"
        onClick={() => setExpanded((prev) => !prev)}
        className="flex w-full items-center justify-between text-left text-xs font-medium text-slate-600 hover:text-slate-900"
      >
        <span className="inline-flex items-center gap-1.5">
          <BookOpen className="h-3.5 w-3.5 text-indigo-500" />
          <span>参考来源（{sources.length} 条已授权知识片段）</span>
        </span>
        <ChevronDown
          className={cn("h-3.5 w-3.5 text-slate-400 transition-transform", expanded && "rotate-180")}
        />
      </button>

      {expanded ? (
        <div className="mt-2.5 space-y-2.5">
          <div className="flex flex-wrap gap-1.5">
            {sources.map((src) => {
              const isSelected = activeIndex === src.index;
              return (
                <button
                  key={`${src.chunkId || src.docId || src.index}-${src.index}`}
                  type="button"
                  onClick={() => setActiveIndex(isSelected ? null : src.index)}
                  className={cn(
                    "inline-flex max-w-full items-center gap-1.5 rounded-lg border px-2.5 py-1 text-xs transition-colors",
                    isSelected
                      ? "border-indigo-300 bg-indigo-50 text-indigo-700 shadow-xs"
                      : "border-slate-200 bg-white text-slate-700 hover:border-indigo-200 hover:bg-indigo-50/40"
                  )}
                  title={src.docName}
                >
                  <span className="inline-flex h-4 min-w-4 items-center justify-center rounded bg-indigo-100 px-1 text-[10px] font-semibold text-indigo-700">
                    {src.index}
                  </span>
                  <FileText className="h-3 w-3 shrink-0 text-slate-400" />
                  <span className="max-w-[180px] truncate">{src.docName}</span>
                  {src.securityLevel && src.securityLevel > 1 ? (
                    <span className="text-[10px] text-amber-600 font-medium">L{src.securityLevel}</span>
                  ) : null}
                </button>
              );
            })}
          </div>

          {activeSource ? (
            <div className="rounded-lg border border-indigo-100 bg-white p-3 text-xs shadow-xs">
              <div className="flex flex-wrap items-center justify-between gap-2 border-b border-slate-100 pb-2">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="font-semibold text-slate-900">
                    [{activeSource.index}] {activeSource.docName}
                  </span>
                  <SecurityLevelBadge level={activeSource.securityLevel ?? 1} className="px-1.5 py-0 text-[10px]" />
                  {activeSource.kbName ? (
                    <span className="rounded bg-slate-100 px-1.5 py-0.5 text-[10px] text-slate-600">
                      知识库：{activeSource.kbName}
                    </span>
                  ) : null}
                  {activeSource.chunkIndex !== null && activeSource.chunkIndex !== undefined ? (
                    <span className="text-[10px] text-slate-400">分块 #{activeSource.chunkIndex + 1}</span>
                  ) : null}
                  {typeof activeSource.score === "number" ? (
                    <span className="text-[10px] text-emerald-600 font-medium">
                      相关度 {Math.min(100, Math.round(activeSource.score * 100))}%
                    </span>
                  ) : null}
                </div>
                <button
                  type="button"
                  onClick={() => setActiveIndex(null)}
                  className="rounded p-0.5 text-slate-400 hover:bg-slate-100 hover:text-slate-600"
                  aria-label="关闭溯源详情"
                >
                  <X className="h-3.5 w-3.5" />
                </button>
              </div>
              <p className="mt-2 whitespace-pre-wrap leading-relaxed text-slate-600">
                {activeSource.snippet}
              </p>
            </div>
          ) : null}
        </div>
      ) : null}
    </div>
  );
});
