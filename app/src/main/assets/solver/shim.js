// Between lib.min.js and core.min.js: gives the solver its two libraries and the page address it expects.
globalThis.require = (name) => (lib.default || lib.lib || lib)[name];
if (typeof document === 'undefined') {
  // The player script expects to be on youtube.com. A worker's own location can't be assigned to.
  Object.defineProperty(globalThis, 'location', {
    value: new URL('https://www.youtube.com/watch?v=yt-dlp-wins'), writable: true, configurable: true,
  });
}
