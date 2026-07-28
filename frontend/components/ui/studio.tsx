"use client"

import type { ElementType, ReactNode } from "react"
import { AnimatePresence, motion, useReducedMotion } from "framer-motion"
import { AlertCircle, CheckCircle2, Loader2 } from "lucide-react"
import { cn } from "@/lib/utils"

/* 背景层：极淡靛蓝顶光，静态、无动画（modern-minimal 克制） */
export function AuroraBackground({ className }: { className?: string }) {
  return (
    <div
      className={cn(
        "pointer-events-none absolute inset-0 overflow-hidden",
        className,
      )}
      aria-hidden
    >
      <div
        className="absolute inset-x-0 top-0 h-[460px]"
        style={{
          background:
            "radial-gradient(120% 100% at 50% 0%, color-mix(in oklch, var(--primary) 8%, transparent), transparent 72%)",
        }}
      />
    </div>
  )
}

/* 页面外壳：内容容器 + 极淡入场 */
export function StudioShell({
  children,
  className,
  centered,
}: {
  children: ReactNode
  className?: string
  centered?: boolean
}) {
  return (
    <div className={cn("relative min-h-[70vh]", className)}>
      <motion.div
        initial={{ opacity: 0 }}
        animate={{ opacity: 1 }}
        transition={{ duration: 0.3, ease: "easeOut" }}
        className={cn(
          "relative flex flex-col gap-5",
          centered && "items-center justify-center",
        )}
      >
        {children}
      </motion.div>
    </div>
  )
}

/* 页头：实色墨标题 + 副标题 + 徽标 + 状态芯片 */
export function PageHeader({
  title,
  subtitle,
  badge,
  chips,
  className,
}: {
  title: ReactNode
  subtitle?: ReactNode
  badge?: ReactNode
  chips?: ReactNode
  className?: string
}) {
  return (
    <motion.div
      initial={{ opacity: 0 }}
      animate={{ opacity: 1 }}
      transition={{ duration: 0.3, ease: "easeOut" }}
      className={cn(
        "flex flex-col gap-4 md:flex-row md:items-end md:justify-between",
        className,
      )}
    >
      <div className="flex flex-col gap-3">
        {badge && <div className="flex flex-wrap items-center gap-2">{badge}</div>}
        <div>
          <h1 className="min-w-0 break-words text-3xl font-bold tracking-tight text-foreground md:text-4xl">
            {title}
          </h1>
          {subtitle && (
            <p className="mt-1.5 text-sm text-muted-foreground">{subtitle}</p>
          )}
        </div>
      </div>
      {chips && <div className="flex flex-wrap items-center gap-2">{chips}</div>}
    </motion.div>
  )
}

/* 卡片：干净白底 + 细描边 + 极淡阴影 + 悬停轻浮 */
export function GlassCard({
  children,
  className,
  contentClassName,
  delay = 0,
  disableHover = false,
}: {
  children: ReactNode
  className?: string
  contentClassName?: string
  delay?: number
  disableHover?: boolean
}) {
  return (
    <motion.div
      initial={{ opacity: 0 }}
      animate={{ opacity: 1 }}
      transition={{ delay, duration: 0.3, ease: "easeOut" }}
      whileHover={disableHover ? undefined : { y: -2 }}
      className={cn(
        "relative rounded-xl border border-border bg-card p-5 shadow-sm transition-shadow duration-200 hover:shadow-md",
        className,
      )}
    >
      <div className={cn("relative z-[2]", contentClassName)}>{children}</div>
    </motion.div>
  )
}

/* 区段小标题 */
export function SectionLabel({
  children,
  className,
}: {
  children: ReactNode
  className?: string
}) {
  return (
    <span
      className={cn(
        "text-[11px] font-medium uppercase tracking-wider text-muted-foreground",
        className,
      )}
    >
      {children}
    </span>
  )
}

/* 状态胶囊：扁平、主题感知、无毛玻璃 */
export function StatusChip({
  icon: Icon,
  children,
  tone = "default",
}: {
  icon?: ElementType
  children: ReactNode
  tone?: "default" | "violet" | "cyan" | "amber" | "emerald"
}) {
  const toneClass = {
    default: "border-border bg-muted text-muted-foreground",
    violet:
      "border-primary/25 bg-accent text-accent-foreground",
    cyan: "border-sky-200/70 bg-sky-50 text-sky-700 dark:border-sky-400/20 dark:bg-sky-500/10 dark:text-sky-300",
    amber:
      "border-amber-200/70 bg-amber-50 text-amber-700 dark:border-amber-400/20 dark:bg-amber-500/10 dark:text-amber-300",
    emerald:
      "border-emerald-200/70 bg-emerald-50 text-emerald-700 dark:border-emerald-400/20 dark:bg-emerald-500/10 dark:text-emerald-300",
  }[tone]
  return (
    <span
      className={cn(
        "inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-xs font-medium",
        toneClass,
      )}
    >
      {Icon && <Icon className="size-3.5" />}
      {children}
    </span>
  )
}

/* 开关：开启=实色靛蓝 */
export function Toggle({
  checked,
  onChange,
  loading = false,
  interactive = true,
}: {
  checked: boolean
  onChange: () => void
  loading?: boolean
  interactive?: boolean
}) {
  const Tag: ElementType = interactive ? "button" : "div"
  const reduce = useReducedMotion()
  return (
    <Tag
      type={interactive ? "button" : undefined}
      role="switch"
      aria-checked={checked}
      onClick={interactive ? onChange : undefined}
      className={cn(
        "relative h-6 w-11 shrink-0 rounded-full transition-colors duration-200",
        checked ? "bg-primary" : "bg-muted-foreground/25",
        loading && "studio-shimmer",
        !interactive && "pointer-events-none",
      )}
    >
      <motion.span
        animate={{ x: checked ? 22 : 2 }}
        transition={
          reduce
            ? { duration: 0 }
            : { type: "spring", stiffness: 500, damping: 32 }
        }
        className="absolute left-0 top-0.5 size-5 rounded-full bg-white shadow-md ring-1 ring-black/5"
      />
    </Tag>
  )
}

/* 错误/成功消息条（自带 AnimatePresence） */
export function MessageBanner({
  tone,
  show,
  children,
}: {
  tone: "error" | "success"
  show: boolean
  children: ReactNode
}) {
  return (
    <AnimatePresence>
      {show && (
        <motion.div
          initial={{ opacity: 0 }}
          animate={{ opacity: 1 }}
          exit={{ opacity: 0 }}
          transition={{ duration: 0.2, ease: "easeOut" }}
          className={cn(
            "flex items-center gap-2 rounded-xl border px-4 py-2.5 text-sm",
            tone === "error"
              ? "border-destructive/20 bg-destructive/5 text-destructive"
              : "border-emerald-200/70 bg-emerald-50 text-emerald-700 dark:border-emerald-400/20 dark:bg-emerald-500/10 dark:text-emerald-300",
          )}
        >
          {tone === "error" ? (
            <AlertCircle className="size-4 shrink-0" />
          ) : (
            <CheckCircle2 className="size-4 shrink-0" />
          )}
          {children}
        </motion.div>
      )}
    </AnimatePresence>
  )
}

/* 空态 / 加载态 */
export function EmptyState({
  children,
  loading,
  className,
}: {
  children?: ReactNode
  loading?: boolean
  className?: string
}) {
  return (
    <div
      className={cn(
        "flex flex-col items-center gap-2 py-12 text-center text-sm text-muted-foreground",
        className,
      )}
    >
      {loading ? (
        <>
          <Loader2 className="size-5 animate-spin text-primary" />
          <span>加载中…</span>
        </>
      ) : (
        children
      )}
    </div>
  )
}

/* 输入框样式（配合 shadcn Input/textarea 使用）：靛蓝聚焦环 */
export const glassInputClass =
  "h-11 border-input bg-background transition-colors placeholder:text-muted-foreground focus-visible:border-primary focus-visible:bg-background focus-visible:ring-primary/20"

/* 独立页外壳（登录/注册/重置）：干净卡片 + 静态顶光 */
export function AuthShell({ children }: { children: ReactNode }) {
  return (
    <div className="relative flex min-h-dvh items-center justify-center overflow-hidden px-4 py-10">
      <AuroraBackground />
      <motion.div
        initial={{ opacity: 0 }}
        animate={{ opacity: 1 }}
        transition={{ duration: 0.3, ease: "easeOut" }}
        className="relative z-10 w-full max-w-md rounded-2xl border border-border bg-card p-8 shadow-xl md:p-10"
      >
        {children}
      </motion.div>
    </div>
  )
}
