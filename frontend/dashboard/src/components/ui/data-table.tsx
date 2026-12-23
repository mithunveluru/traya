import { useState } from "react";
import {
  flexRender,
  getCoreRowModel,
  getPaginationRowModel,
  getSortedRowModel,
  useReactTable,
  type ColumnDef,
  type SortingState,
  type VisibilityState,
} from "@tanstack/react-table";
import {
  ArrowDown,
  ArrowUp,
  ChevronLeft,
  ChevronRight,
  ChevronsUpDown,
  Columns3,
} from "lucide-react";
import * as DropdownMenu from "@radix-ui/react-dropdown-menu";
import { cn } from "@/lib/utils";
import { Button } from "./button";

/**
 * The one table. Sorting, sticky headers, column visibility and keyboard row
 * navigation live here so four pages stop re-deriving them.
 *
 * Rows are focusable and arrow-navigable: an engineer scanning an incident
 * list should never have to reach for the mouse. Row activation is Enter,
 * matching the command palette.
 */
export function DataTable<T>({
  data,
  columns,
  onRowClick,
  initialSorting = [],
  rowLabel,
  caption,
  pageSize,
  className,
}: {
  data: T[];
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  columns: ColumnDef<T, any>[];
  onRowClick?: (row: T) => void;
  initialSorting?: SortingState;
  /** Accessible name for a row, e.g. the incident title. */
  rowLabel?: (row: T) => string;
  /** Describes the table to screen readers. */
  caption?: string;
  /** Omit for a single page. Paging happens after sorting, never before. */
  pageSize?: number;
  className?: string;
}) {
  const [sorting, setSorting] = useState<SortingState>(initialSorting);
  const [columnVisibility, setColumnVisibility] = useState<VisibilityState>({});

  const table = useReactTable({
    data,
    columns,
    state: { sorting, columnVisibility },
    onSortingChange: setSorting,
    onColumnVisibilityChange: setColumnVisibility,
    getCoreRowModel: getCoreRowModel(),
    getSortedRowModel: getSortedRowModel(),
    ...(pageSize
      ? {
          getPaginationRowModel: getPaginationRowModel(),
          initialState: { pagination: { pageSize, pageIndex: 0 } },
        }
      : {}),
  });

  const hideable = table.getAllLeafColumns().filter((c) => c.getCanHide() && c.id);

  return (
    <div className={cn("flex flex-col gap-2", className)}>
      {hideable.length > 1 && (
        <div className="flex justify-end">
          <DropdownMenu.Root>
            <DropdownMenu.Trigger asChild>
              <Button size="sm" variant="ghost">
                <Columns3 size={14} />
                Columns
              </Button>
            </DropdownMenu.Trigger>
            <DropdownMenu.Portal>
              <DropdownMenu.Content
                align="end"
                sideOffset={4}
                className="z-50 min-w-[180px] rounded-[var(--radius-control)] border border-hairline bg-surface p-1 shadow-[var(--shadow-pop)]"
              >
                {hideable.map((column) => (
                  <DropdownMenu.CheckboxItem
                    key={column.id}
                    checked={column.getIsVisible()}
                    onCheckedChange={(v) => column.toggleVisibility(Boolean(v))}
                    className="flex cursor-pointer items-center gap-2 rounded-[6px] px-2 py-1.5 text-[13px] text-ink-2 outline-none data-[highlighted]:bg-sunken data-[highlighted]:text-ink"
                  >
                    <span className="w-3 text-brand">
                      <DropdownMenu.ItemIndicator>✓</DropdownMenu.ItemIndicator>
                    </span>
                    {typeof column.columnDef.header === "string"
                      ? column.columnDef.header
                      : column.id}
                  </DropdownMenu.CheckboxItem>
                ))}
              </DropdownMenu.Content>
            </DropdownMenu.Portal>
          </DropdownMenu.Root>
        </div>
      )}

      <div className="overflow-x-auto">
        <table className="w-full border-collapse text-sm">
          {caption && <caption className="sr-only">{caption}</caption>}
          <thead>
            {table.getHeaderGroups().map((group) => (
              <tr key={group.id}>
                {group.headers.map((header) => {
                  const sortable = header.column.getCanSort();
                  const direction = header.column.getIsSorted();
                  return (
                    <th
                      key={header.id}
                      scope="col"
                      style={{ width: header.column.columnDef.size }}
                      aria-sort={
                        direction === "asc"
                          ? "ascending"
                          : direction === "desc"
                            ? "descending"
                            : sortable
                              ? "none"
                              : undefined
                      }
                      className="sticky top-0 z-10 border-b border-hairline bg-sunken/70 px-4 py-2.5 text-left text-[12px] font-medium text-ink-3 backdrop-blur"
                    >
                      {header.isPlaceholder ? null : sortable ? (
                        <button
                          onClick={header.column.getToggleSortingHandler()}
                          className={cn(
                            "inline-flex items-center gap-1 transition-colors hover:text-ink",
                            direction && "text-ink",
                          )}
                        >
                          {flexRender(header.column.columnDef.header, header.getContext())}
                          {direction === "asc" ? (
                            <ArrowUp size={11} />
                          ) : direction === "desc" ? (
                            <ArrowDown size={11} />
                          ) : (
                            <ChevronsUpDown
                              size={11}
                              className="opacity-0 group-hover:opacity-40"
                            />
                          )}
                        </button>
                      ) : (
                        flexRender(header.column.columnDef.header, header.getContext())
                      )}
                    </th>
                  );
                })}
              </tr>
            ))}
          </thead>
          <tbody>
            {table.getRowModel().rows.map((row) => (
              <tr
                key={row.id}
                tabIndex={onRowClick ? 0 : undefined}
                aria-label={rowLabel?.(row.original)}
                onClick={onRowClick ? () => onRowClick(row.original) : undefined}
                onKeyDown={(e) => {
                  if (e.key === "ArrowDown") {
                    e.preventDefault();
                    (e.currentTarget.nextElementSibling as HTMLElement | null)?.focus();
                  } else if (e.key === "ArrowUp") {
                    e.preventDefault();
                    (e.currentTarget.previousElementSibling as HTMLElement | null)?.focus();
                  } else if (e.key === "Enter" && onRowClick) {
                    e.preventDefault();
                    onRowClick(row.original);
                  }
                }}
                className={cn(
                  "group transition-colors last:[&>td]:border-0",
                  onRowClick && "cursor-pointer hover:bg-sunken/70",
                )}
              >
                {row.getVisibleCells().map((cell) => (
                  <td key={cell.id} className="border-b border-hairline px-4 py-3 align-middle">
                    {flexRender(cell.column.columnDef.cell, cell.getContext())}
                  </td>
                ))}
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      {pageSize && table.getPageCount() > 1 && (
        <div className="mt-2 flex items-center justify-between">
          <span className="tnum text-[13px] text-ink-3">
            {table.getState().pagination.pageIndex * pageSize + 1}–
            {Math.min(
              (table.getState().pagination.pageIndex + 1) * pageSize,
              table.getFilteredRowModel().rows.length,
            )}{" "}
            of {table.getFilteredRowModel().rows.length}
          </span>
          <div className="flex items-center gap-2">
            <Button
              size="sm"
              disabled={!table.getCanPreviousPage()}
              onClick={() => table.previousPage()}
            >
              <ChevronLeft size={14} /> Previous
            </Button>
            <Button size="sm" disabled={!table.getCanNextPage()} onClick={() => table.nextPage()}>
              Next <ChevronRight size={14} />
            </Button>
          </div>
        </div>
      )}
    </div>
  );
}
