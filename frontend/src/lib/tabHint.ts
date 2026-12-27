/** True when a horizontally scrolling strip has more content to the right. */
export function hasMoreToRight(scrollLeft: number, clientWidth: number, scrollWidth: number): boolean {
  return scrollWidth - clientWidth > 1 && scrollLeft + clientWidth < scrollWidth - 1;
}
