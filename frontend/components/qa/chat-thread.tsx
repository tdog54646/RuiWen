"use client"

import { useEffect, useRef } from "react"
import Link from "next/link"
import { motion, AnimatePresence } from "framer-motion"
import { ArrowRight, Bot, Sparkles } from "lucide-react"
import { MarkdownRenderer } from "@/components/ui/markdown-renderer"
import { DraftCard } from "@/components/qa/draft-card"
import { cn } from "@/lib/utils"
import type { DraftPayload, MessageRole, QaMessage, SourceArticle } from "@/lib/types"

export function ChatThread({
  messages,
  streamingContent,
  isStreaming,
  className,
  suggestions,
  onSuggestion,
}: {
  messages: QaMessage[]
  streamingContent: string
  isStreaming: boolean
  className?: string
  suggestions?: string[]
  onSuggestion?: (text: string) => void
}) {
  const endRef = useRef<HTMLDivElement>(null)

  useEffect(() => {
    endRef.current?.scrollIntoView({ behavior: "smooth" })
  }, [messages, streamingContent, isStreaming])

  const showEmpty =
    messages.length === 0 && !isStreaming && !streamingContent

  return (
    <div className={cn("overflow-y-auto px-4 py-6 md:px-8", className)}>
      <div className="mx-auto w-full max-w-3xl space-y-7">
        {showEmpty ? (
          <EmptyState suggestions={suggestions} onSuggestion={onSuggestion} />
        ) : (
          <AnimatePresence initial={false}>
            {messages.map((m) => (
              <MessageItem key={m.id} role={m.role} content={m.content} sources={m.sources} draft={m.draft} imageUrls={m.imageUrls} />
            ))}
            {(isStreaming || streamingContent) && (
              <MessageItem
                role="assistant"
                content={streamingContent}
                streaming={isStreaming}
              />
            )}
          </AnimatePresence>
        )}
        <div ref={endRef} />
      </div>
    </div>
  )
}

function EmptyState({
  suggestions,
  onSuggestion,
}: {
  suggestions?: string[]
  onSuggestion?: (text: string) => void
}) {
  return (
    <div className="flex flex-col items-center justify-center py-14 text-center">
      <motion.div
        initial={{ opacity: 0 }}
        animate={{ opacity: 1 }}
        transition={{ duration: 0.3, ease: "easeOut" }}
        className="mb-6 flex size-14 items-center justify-center rounded-2xl bg-accent text-accent-foreground"
      >
        <Sparkles className="size-6" />
      </motion.div>

      <h3 className="text-2xl font-bold tracking-tight text-foreground">
        向知识库提问
      </h3>
      <p className="mt-2 text-sm text-muted-foreground">
        支持多轮追问，AI 会记住上下文与你
      </p>

      {suggestions && suggestions.length > 0 && (
        <div className="mt-8 grid w-full max-w-lg gap-2">
          {suggestions.map((s) => (
            <button
              key={s}
              type="button"
              onClick={() => onSuggestion?.(s)}
              className="group flex items-center justify-between gap-3 rounded-xl border border-border bg-card px-4 py-3 text-left text-sm text-muted-foreground transition-colors hover:border-primary/30 hover:bg-accent hover:text-accent-foreground"
            >
              <span>{s}</span>
              <ArrowRight className="size-4 shrink-0 text-muted-foreground/60 transition-transform group-hover:translate-x-0.5 group-hover:text-accent-foreground" />
            </button>
          ))}
        </div>
      )}
    </div>
  )
}

function MessageItem({
  role,
  content,
  streaming,
  sources,
  draft,
  imageUrls,
}: {
  role: MessageRole
  content: string
  streaming?: boolean
  sources?: SourceArticle[]
  draft?: DraftPayload
  imageUrls?: string[]
}) {
  if (role === "user") {
    const imgs = imageUrls && imageUrls.length > 0 ? imageUrls : undefined
    return (
      <motion.div
        initial={{ opacity: 0 }}
        animate={{ opacity: 1 }}
        transition={{ duration: 0.25, ease: "easeOut" }}
        className="flex flex-col items-end gap-1.5"
      >
        {imgs && (
          <div className="flex max-w-[80%] flex-wrap justify-end gap-1.5">
            {imgs.map((url, idx) => (
              <img
                key={url + idx}
                src={url}
                alt="附件"
                className="max-h-52 rounded-2xl rounded-br-md object-cover shadow-sm ring-1 ring-border"
              />
            ))}
          </div>
        )}
        {content && (
          <div className="max-w-[80%] whitespace-pre-wrap rounded-2xl rounded-br-md bg-primary px-4 py-2.5 text-sm leading-relaxed text-primary-foreground shadow-sm">
            {content}
          </div>
        )}
      </motion.div>
    )
  }

  // AI：无气泡，头像 + 内容铺开（更适合长 Markdown，视觉更轻盈高级）
  return (
    <motion.div
      initial={{ opacity: 0 }}
      animate={{ opacity: 1 }}
      transition={{ duration: 0.25, ease: "easeOut" }}
      className="flex gap-3"
    >
      <div className="flex size-8 shrink-0 items-center justify-center rounded-xl bg-accent text-accent-foreground">
        <Bot className="size-4" />
      </div>
      <div className="min-w-0 flex-1 pt-0.5 text-foreground">
        {content ? (
          <MarkdownRenderer content={content} className="prose-sm max-w-none" />
        ) : (
          <span className="text-sm text-muted-foreground">思考中…</span>
        )}
        {streaming && (
          <span className="ml-0.5 inline-block h-4 w-[2px] animate-pulse rounded-full bg-primary align-middle" />
        )}
        {sources && sources.length > 0 && <Recommendations sources={sources} />}
        {draft && <DraftCard draft={draft} />}
      </div>
    </motion.div>
  )
}

/** 回答下方「为您推荐」：命中知识库的文章，点击跳转详情页。 */
function Recommendations({ sources }: { sources: SourceArticle[] }) {
  return (
    <div className="mt-3 rounded-xl border border-border bg-muted/50 p-3">
      <div className="mb-2 flex items-center gap-1.5 text-xs font-semibold text-muted-foreground">
        <Sparkles className="size-3.5 text-primary" />
        为您推荐
      </div>
      <ol className="space-y-1.5">
        {sources.map((s, i) => (
          <li key={s.postId}>
            <Link
              href={`/app/posts/${s.postId}`}
              className="group flex items-start gap-2 text-sm text-foreground transition-colors hover:text-primary"
            >
              <span className="mt-0.5 flex size-4 shrink-0 items-center justify-center rounded bg-accent text-[11px] font-medium text-accent-foreground">
                {i + 1}
              </span>
              <span className="underline-offset-2 group-hover:underline">
                {s.title || "未命名文章"}
              </span>
            </Link>
          </li>
        ))}
      </ol>
    </div>
  )
}
