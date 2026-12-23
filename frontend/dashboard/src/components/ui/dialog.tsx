import * as React from "react";
import * as DialogPrimitive from "@radix-ui/react-dialog";
import { AnimatePresence, motion } from "framer-motion";
import { X } from "lucide-react";
import { cn } from "@/lib/utils";
import { DURATION, EASE, fastTransition, transition } from "@/lib/motion";

/**
 * Radix dialog: focus trap, scroll lock, escape and outside-click dismissal,
 * and correct aria wiring come from the primitive rather than being re-derived.
 *
 * `forceMount` hands unmounting to AnimatePresence so the panel can animate
 * *out* — the one thing CSS cannot express, since a removed element has
 * nothing left to transition.
 */
const Dialog = DialogPrimitive.Root;
const DialogTrigger = DialogPrimitive.Trigger;
const DialogTitle = DialogPrimitive.Title;
const DialogDescription = DialogPrimitive.Description;

const MotionOverlay = motion.create(DialogPrimitive.Overlay);
const MotionContent = motion.create(DialogPrimitive.Content);

// React's drag and animation handlers collide with Framer's own; the wrapped
// component takes Framer's, so React's are dropped from the public surface
type ContentProps = Omit<
  React.ComponentPropsWithoutRef<typeof DialogPrimitive.Content>,
  "onDrag" | "onDragStart" | "onDragEnd" | "onAnimationStart" | "onAnimationEnd"
>;

function DialogContent({
  className,
  children,
  showClose = false,
  ...props
}: ContentProps & { showClose?: boolean }) {
  return (
    <DialogPrimitive.Portal forceMount>
      <MotionOverlay
        forceMount
        initial={{ opacity: 0 }}
        animate={{ opacity: 1 }}
        exit={{ opacity: 0 }}
        transition={fastTransition}
        className="fixed inset-0 z-50 bg-[#2a2015]/25 backdrop-blur-[2px]"
      />
      <MotionContent
        forceMount
        initial={{ opacity: 0, y: -6, scale: 0.985 }}
        animate={{ opacity: 1, y: 0, scale: 1 }}
        exit={{ opacity: 0, scale: 0.99, transition: { duration: DURATION.fast, ease: EASE } }}
        transition={transition}
        className={cn(
          "fixed left-1/2 top-[12vh] z-50 w-full max-w-xl -translate-x-1/2 overflow-hidden rounded-[var(--radius-card)] border border-hairline bg-surface shadow-[var(--shadow-pop)]",
          className,
        )}
        {...props}
      >
        {children}
        {showClose && (
          <DialogPrimitive.Close
            className="absolute right-3 top-3 rounded-md text-ink-3 transition-colors hover:text-ink"
            aria-label="Close"
          >
            <X size={16} />
          </DialogPrimitive.Close>
        )}
      </MotionContent>
    </DialogPrimitive.Portal>
  );
}

/** Wraps the trigger/content pair so exit animations get a chance to run. */
function AnimatedDialog({
  open,
  onOpenChange,
  children,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  children: React.ReactNode;
}) {
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <AnimatePresence>{open && children}</AnimatePresence>
    </Dialog>
  );
}

export { AnimatedDialog as Dialog, DialogTrigger, DialogContent, DialogTitle, DialogDescription };
