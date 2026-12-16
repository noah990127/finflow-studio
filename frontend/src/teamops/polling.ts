// Do not synchronize thousands of tabs after login, a common meeting or an outage.
// Hidden tabs stop in their owning component. Keep active work fresh and back off a badge.
export function pollDelay(failures: number, active: boolean, focused: boolean, random = Math.random()) {
  const normal = active && focused ? 3000 : active ? 5000 : focused ? 6000 : 8000
  const delay = Math.min(27000, normal * 2 ** Math.min(4, failures))
  return Math.round(delay * (0.9 + random * 0.2))
}
