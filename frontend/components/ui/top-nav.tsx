"use client"

import { Home, LogOut, MessageSquare, PenSquare, Search, Trophy, User } from "lucide-react"
import Link from "next/link"
import { usePathname, useRouter } from "next/navigation"
import { useEffect, useState } from "react"

import { useAuth } from "@/components/auth/auth-context"
import { LineLogo } from "@/components/brand/line-logo"
import { UserAvatar } from "@/components/ui/user-avatar"
import { cn } from "@/lib/utils"

const navItems = [
  { href: "/app", label: "首页", icon: Home },
  { href: "/app/search", label: "搜索", icon: Search },
  { href: "/app/posts/create", label: "创作", icon: PenSquare },
  { href: "/app/leaderboard", label: "排行榜", icon: Trophy },
  { href: "/app/profile", label: "我的", icon: User },
  { href: "/app/qa", label: "AI问答", icon: MessageSquare },
] as const

export function TopNav() {
  const { user, logout, isLoading } = useAuth()
  const router = useRouter()
  const pathname = usePathname()
  const displayName = user?.nickname || user?.lineId || user?.email || "未登录用户"

  // 顶部细阴影：仅滚动后浮现（CSS 过渡，无动效库）
  const [scrolled, setScrolled] = useState(false)
  useEffect(() => {
    const onScroll = () => setScrolled(window.scrollY > 8)
    onScroll()
    window.addEventListener("scroll", onScroll, { passive: true })
    return () => window.removeEventListener("scroll", onScroll)
  }, [])

  return (
    <header
      className={cn(
        "fixed inset-x-0 top-0 z-40 border-b border-border bg-background/80 backdrop-blur-md transition-shadow duration-300",
        scrolled && "shadow-sm",
      )}
    >
      <nav
        aria-label="主导航"
        className="mx-auto flex h-16 w-full max-w-[1400px] items-center gap-2 px-4 sm:gap-4 sm:px-6"
      >
        {/* 品牌 */}
        <Link
          href="/app"
          aria-label="Line 首页"
          className="flex shrink-0 items-center gap-2 rounded-lg px-1 py-1 outline-none focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background"
        >
          <LineLogo variant="mark" className="size-7 shrink-0" priority />
          <span className="text-base font-semibold tracking-tight text-foreground">
            Line
          </span>
        </Link>

        {/* 导航项：移动端仅图标，桌面端图标+文字；活动项=靛蓝胶囊 */}
        <div className="no-scrollbar relative flex flex-1 items-center justify-center gap-0.5 overflow-x-auto md:gap-1">
          {navItems.map(({ href, label, icon: Icon }) => {
            const isActive =
              href === "/app" ? pathname === "/app" : pathname.startsWith(href)
            return (
              <Link
                key={href}
                href={href}
                title={label}
                aria-label={label}
                aria-current={isActive ? "page" : undefined}
                className={cn(
                  "flex h-9 shrink-0 items-center gap-1.5 rounded-full px-2.5 text-[13px] font-medium outline-none transition-colors duration-150 focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background md:px-3",
                  isActive
                    ? "bg-accent text-accent-foreground"
                    : "text-muted-foreground hover:bg-muted hover:text-foreground",
                )}
              >
                <Icon className="size-4 shrink-0" />
                <span className="whitespace-nowrap md:inline">{label}</span>
              </Link>
            )
          })}
        </div>

        {/* 右侧：后台 + 头像 + 登出 */}
        <div className="flex shrink-0 items-center gap-0.5">
          {user && (user.role === "ADMIN" || user.role === "SUPER_ADMIN") && (
            <Link
              href="/admin"
              title="后台管理"
              aria-label="后台管理"
              className="hidden h-9 items-center rounded-full px-3 text-[13px] font-medium text-muted-foreground outline-none transition-colors hover:bg-muted hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background sm:inline-flex"
            >
              后台
            </Link>
          )}
          <Link
            href={
              isLoading
                ? "/app/profile"
                : user
                  ? "/app/profile/edit"
                  : `/login?next=${encodeURIComponent(pathname)}`
            }
            aria-label={isLoading ? "我的" : displayName}
            title={isLoading ? "我的" : displayName}
            className="rounded-full p-0.5 outline-none transition-colors hover:bg-muted focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background"
          >
            <UserAvatar
              src={isLoading ? undefined : user?.avatar || undefined}
              nickname={isLoading ? undefined : displayName}
              size="sm"
              className="size-8 ring-1 ring-border"
            />
          </Link>
          {user && (
            <button
              type="button"
              onClick={async () => {
                await logout()
                router.push("/login")
              }}
              aria-label="退出登录"
              title="退出登录"
              className="flex size-9 items-center justify-center rounded-full text-muted-foreground outline-none transition-colors hover:bg-muted hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-offset-2 focus-visible:ring-offset-background"
            >
              <LogOut className="size-4" />
            </button>
          )}
        </div>
      </nav>
    </header>
  )
}
