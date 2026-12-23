import type { Transition, Variants } from "framer-motion";

/**
 * Every duration and curve in the product, in one place.
 *
 * Motion here has one job: explain a relationship the layout cannot. A thing
 * that moved, moved from somewhere. A thing that appeared, was not there
 * before. Nothing animates to be noticed.
 *
 * The curve is the same `cubic-bezier(.16, 1, .3, 1)` the CSS layer uses, so
 * a Framer-driven element and a CSS-driven one next to it decelerate
 * identically. No spring — springs overshoot, and an overshoot in an
 * operations console reads as instability.
 */
export const EASE = [0.16, 1, 0.3, 1] as const;

export const DURATION = {
  /** Micro-feedback: hover, press, colour. */
  fast: 0.12,
  /** The default — entrances, indicators, collapses. */
  base: 0.16,
  /** Larger displacements, where `base` would look snatched. */
  slow: 0.22,
} as const;

export const transition: Transition = { duration: DURATION.base, ease: EASE };
export const fastTransition: Transition = { duration: DURATION.fast, ease: EASE };

/** Entering content rises a little, because it arrived from below the fold of attention. */
export const riseIn: Variants = {
  hidden: { opacity: 0, y: 4 },
  visible: { opacity: 1, y: 0, transition },
  exit: { opacity: 0, transition: fastTransition },
};

/**
 * A list whose items arrive in sequence. The stagger is deliberately below
 * the threshold of feeling like a queue — it conveys order, not delay.
 */
export const staggerParent: Variants = {
  hidden: {},
  visible: { transition: { staggerChildren: 0.03 } },
};
