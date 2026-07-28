"use client"

import { useEffect, useState } from "react"
import Link from "next/link"
import { useParams } from "next/navigation"
import { AnimatePresence, motion } from "framer-motion"
import { LikeFavBar } from "@/components/ui/like-fav-bar"
import { FollowButton } from "@/components/ui/follow-button"
import { MarkdownRenderer } from "@/components/ui/markdown-renderer"
import { UserAvatar } from "@/components/ui/user-avatar"
import { Button } from "@/components/ui/button"
import {
  MessageBanner,
  SectionLabel,
  StudioShell,
} from "@/components/ui/studio"
import { useAuth } from "@/components/auth/auth-context"
import { knowpostService, withCacheBuster } from "@/lib/api/knowpost"
import type { KnowpostDetailResponse } from "@/lib/types/knowpost"
import { cn } from "@/lib/utils"
import {
  X,
  ChevronLeft,
  ChevronRight,
  Loader2,
  FileDown,
  Globe,
  Lock,
} from "lucide-react"
import { toast } from "sonner"

export default function PostDetailPage() {
  const params = useParams<{ id: string }>()
  const id = params.id
  const { tokens, user } = useAuth()
  const [detail, setDetail] = useState<KnowpostDetailResponse | null>(null)
  const [contentText, setContentText] = useState("")
  const [contentError, setContentError] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [previewOpen, setPreviewOpen] = useState(false)
  const [previewIndex, setPreviewIndex] = useState(0)

  const [exporting, setExporting] = useState(false)

  useEffect(() => {
    let cancelled = false
    if (!id) return
    knowpostService
      .detail(id, tokens?.accessToken ?? undefined)
      .then(async (resp) => {
        if (cancelled) return
        setDetail(resp)
        if (resp.contentUrl) {
          try {
            const text = await fetch(withCacheBuster(resp.contentUrl), {
              credentials: "omit",
            }).then((r) => {
              if (!r.ok) throw new Error(`HTTP ${r.status}`)
              return r.text()
            })
            if (!cancelled) setContentText(text)
          } catch {
            if (!cancelled)
              setContentError("正文暂不可读，可能为非公开或跨域受限")
          }
        }
      })
      .catch((err) => {
        if (!cancelled) setError(err instanceof Error ? err.message : "加载失败")
      })
    return () => {
      cancelled = true
    }
  }, [id, tokens?.accessToken])

  const handleExportPdf = async () => {
    if (!id || !detail) return
    setExporting(true)
    try {
      await knowpostService.exportPdf(id, tokens?.accessToken, detail.title)
      toast.success("已导出 PDF")
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "导出失败")
    } finally {
      setExporting(false)
    }
  }

  const isSelf = detail?.authorId && user?.id === detail.authorId

  const uniqueTags = (detail?.tags ?? []).reduce<string[]>(
    (acc, tag) => (acc.includes(tag) ? acc : [...acc, tag]),
    [],
  )

  const publishDate = detail?.publishTime
    ? new Date(
        Number(detail.publishTime) > 1e15
          ? Number(detail.publishTime) / 1000
          : Number(detail.publishTime),
      ).toLocaleDateString("zh-CN")
    : null

  return (
    <StudioShell className="mx-auto max-w-3xl">
      <MessageBanner tone="error" show={!!error}>
        {error}
      </MessageBanner>

      {/* 文章头部 */}
      <header className="flex flex-col gap-4">
        {(uniqueTags.length > 0 || detail) && (
          <div className="flex flex-wrap items-center gap-1.5">
            {uniqueTags.map((tag) => (
              <span
                key={tag}
                className="rounded-full bg-accent px-2 py-0.5 text-[11px] font-medium text-accent-foreground"
              >
                #{tag}
              </span>
            ))}
            {detail && (
              <span
                className={cn(
                  "inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[11px] font-medium",
                  detail.visible === "public"
                    ? "border-emerald-200/70 bg-emerald-50 text-emerald-700 dark:border-emerald-400/20 dark:bg-emerald-500/10 dark:text-emerald-300"
                    : "border-border bg-muted text-muted-foreground",
                )}
              >
                {detail.visible === "public" ? (
                  <Globe className="size-3" />
                ) : (
                  <Lock className="size-3" />
                )}
                {detail.visible === "public" ? "公开" : "私密"}
              </span>
            )}
          </div>
        )}

        <h1 className="min-w-0 break-words text-3xl font-bold tracking-tight text-foreground md:text-4xl">
          {detail?.title ?? "加载中..."}
        </h1>

        {/* 作者 + 日期 */}
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="flex items-center gap-3">
            {(detail?.authorAvatar || detail?.authorNickname) &&
              (detail?.authorId ? (
                <Link
                  href={`/app/profile/${detail.authorId}`}
                  className="flex items-center gap-2.5 rounded-full outline-none transition-opacity hover:opacity-80 focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background"
                >
                  <UserAvatar
                    src={detail.authorAvatar}
                    nickname={detail.authorNickname}
                    className="size-9 ring-1 ring-border"
                  />
                  <span className="text-sm font-semibold text-foreground">
                    {detail.authorNickname}
                  </span>
                </Link>
              ) : (
                <div className="flex items-center gap-2.5">
                  <UserAvatar
                    src={detail.authorAvatar}
                    nickname={detail.authorNickname}
                    className="size-9 ring-1 ring-border"
                  />
                  <span className="text-sm font-semibold text-foreground">
                    {detail.authorNickname}
                  </span>
                </div>
              ))}
            {detail?.authorId && !isSelf && (
              <FollowButton targetUserId={detail.authorId} />
            )}
          </div>
          {publishDate && (
            <span className="text-sm text-muted-foreground">
              发布于 {publishDate}
            </span>
          )}
        </div>
      </header>

      {/* 正文：直接在纸面上阅读，不套卡片 */}
      <div className="relative">
        {contentText ? (
          <MarkdownRenderer content={contentText} />
        ) : (
          <span className="text-sm text-muted-foreground">暂无内容</span>
        )}
        <MessageBanner tone="error" show={!!contentError}>
          {contentError}
        </MessageBanner>
      </div>

      {/* 图片画廊 */}
      {detail?.images?.length ? (
        <section className="flex flex-col gap-3">
          <SectionLabel>图片</SectionLabel>
          <div className="flex gap-3 overflow-x-auto pb-2">
            {detail.images.map((src, idx) => (
              <motion.button
                key={idx}
                type="button"
                whileHover={{ y: -2 }}
                className="aspect-[3/4] w-40 shrink-0 cursor-pointer overflow-hidden rounded-xl ring-1 ring-border"
                onClick={() => {
                  setPreviewIndex(idx)
                  setPreviewOpen(true)
                }}
              >
                <img
                  className="size-full object-cover"
                  src={src}
                  alt={detail.title}
                />
              </motion.button>
            ))}
          </div>
        </section>
      ) : null}

      {/* 互动底栏 */}
      {detail && (
        <div className="flex flex-wrap items-center justify-between gap-3 border-t border-border pt-4">
          <LikeFavBar
            entityId={detail.id}
            initialCounts={{
              like: detail.likeCount ?? 0,
              fav: detail.favoriteCount ?? 0,
            }}
            initialState={{
              liked: detail.liked,
              faved: detail.faved,
            }}
          />
          <Button
            size="sm"
            variant="outline"
            onClick={handleExportPdf}
            disabled={exporting}
            className="gap-1.5"
          >
            {exporting ? (
              <Loader2 className="size-3.5 animate-spin" />
            ) : (
              <FileDown className="size-3.5" />
            )}
            {exporting ? "导出中…" : "导出 PDF"}
          </Button>
        </div>
      )}

      {/* 图片预览灯箱 */}
      <AnimatePresence>
        {previewOpen && detail?.images?.length ? (
          <motion.div
            initial={{ opacity: 0 }}
            animate={{ opacity: 1 }}
            exit={{ opacity: 0 }}
            className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 backdrop-blur-sm"
            onClick={() => setPreviewOpen(false)}
          >
            <div
              className="relative max-h-[80vh] max-w-[900px]"
              onClick={(e) => e.stopPropagation()}
            >
              <motion.img
                key={previewIndex}
                initial={{ opacity: 0, scale: 0.96 }}
                animate={{ opacity: 1, scale: 1 }}
                transition={{ duration: 0.2, ease: "easeOut" }}
                className="max-h-[80vh] rounded-xl object-contain shadow-2xl"
                src={detail.images[previewIndex]}
                alt={detail.title}
              />
              <button
                aria-label="上一张"
                className="absolute left-2 top-1/2 flex size-9 -translate-y-1/2 items-center justify-center rounded-full border border-border bg-background/90 text-muted-foreground backdrop-blur transition-colors hover:bg-background hover:text-foreground"
                onClick={() =>
                  setPreviewIndex(
                    (i) =>
                      (i - 1 + detail.images.length) % detail.images.length,
                  )
                }
              >
                <ChevronLeft className="size-5" />
              </button>
              <button
                aria-label="下一张"
                className="absolute right-2 top-1/2 flex size-9 -translate-y-1/2 items-center justify-center rounded-full border border-border bg-background/90 text-muted-foreground backdrop-blur transition-colors hover:bg-background hover:text-foreground"
                onClick={() =>
                  setPreviewIndex((i) => (i + 1) % detail.images.length)
                }
              >
                <ChevronRight className="size-5" />
              </button>
              <button
                aria-label="关闭"
                className="absolute right-2 top-2 flex size-8 items-center justify-center rounded-full border border-border bg-background/90 text-muted-foreground backdrop-blur transition-colors hover:bg-background hover:text-foreground"
                onClick={() => setPreviewOpen(false)}
              >
                <X className="size-4" />
              </button>
            </div>
          </motion.div>
        ) : null}
      </AnimatePresence>
    </StudioShell>
  )
}
