import { Fragment } from "react";
import { Link } from "react-router-dom";
import { ChevronRight } from "lucide-react";

/**
 * Where you are, and the way back out. An ordered list because the trail is
 * a hierarchy, not a set — the last crumb is the current page and is marked
 * `aria-current`, never linked to itself.
 */
export default function Breadcrumbs({ trail }: { trail: { label: string; to?: string }[] }) {
  return (
    <nav aria-label="Breadcrumb">
      <ol className="flex flex-wrap items-center gap-1 text-[13px]">
        {trail.map((crumb, i) => {
          const last = i === trail.length - 1;
          return (
            <Fragment key={`${crumb.label}-${i}`}>
              <li className="min-w-0">
                {crumb.to && !last ? (
                  <Link to={crumb.to} className="text-ink-3 transition-colors hover:text-ink">
                    {crumb.label}
                  </Link>
                ) : (
                  <span aria-current={last ? "page" : undefined} className="truncate text-ink-2">
                    {crumb.label}
                  </span>
                )}
              </li>
              {!last && (
                <li aria-hidden className="text-hairline-strong">
                  <ChevronRight size={13} />
                </li>
              )}
            </Fragment>
          );
        })}
      </ol>
    </nav>
  );
}
