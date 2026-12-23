import type { ReactNode } from "react";
import { NavLink } from "react-router-dom";
import { motion } from "framer-motion";
import type { LucideIcon } from "lucide-react";
import { Tooltip, TooltipContent, TooltipTrigger } from "@/components/ui";
import { DURATION, EASE } from "@/lib/motion";
import { cn } from "@/lib/utils";

/**
 * One navigation destination. Selection is carried by weight, a neutral
 * surface and a shared-layout rail — never by a saturated fill, because
 * terracotta means "interactive" and the warm hues mean state.
 *
 * The rail is a single `layoutId` element: Framer moves it between items
 * rather than cross-fading two of them, which is what reads as "you moved
 * here" instead of "something else lit up".
 */
export default function NavItem({
  to,
  label,
  icon: Icon,
  end,
  badge,
  rail,
  nested,
}: {
  to: string;
  label: string;
  icon: LucideIcon;
  end?: boolean;
  badge?: ReactNode;
  /** Icon-only form: no label, tooltip stands in for it. */
  rail: boolean;
  nested?: boolean;
}) {
  const link = (
    <NavLink
      to={to}
      end={end}
      className={({ isActive }) =>
        cn(
          "group relative flex h-8 items-center gap-2.5 rounded-[var(--radius-control)] text-[13px] transition-colors",
          nested && !rail ? "pl-7 pr-2" : "px-2",
          isActive
            ? "bg-surface font-medium text-ink shadow-[var(--shadow-raise)]"
            : "text-ink-2 hover:bg-surface/70 hover:text-ink",
        )
      }
    >
      {({ isActive }) => (
        <>
          {isActive && (
            <motion.span
              layoutId="nav-rail"
              aria-hidden
              className="absolute -left-2.5 bottom-1 top-1 w-[2px] rounded-full bg-brand"
              transition={{ duration: DURATION.slow, ease: EASE }}
            />
          )}
          <Icon
            size={15}
            className={cn(
              "shrink-0 transition-colors",
              isActive ? "text-brand" : "text-ink-3 group-hover:text-ink-2",
            )}
          />
          {!rail && <span className="truncate">{label}</span>}
          {badge != null && <span className="ml-auto shrink-0">{badge}</span>}
        </>
      )}
    </NavLink>
  );

  if (!rail) return link;

  return (
    <Tooltip>
      <TooltipTrigger asChild>{link}</TooltipTrigger>
      <TooltipContent side="right">{label}</TooltipContent>
    </Tooltip>
  );
}
