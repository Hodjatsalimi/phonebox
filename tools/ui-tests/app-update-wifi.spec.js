const { test, expect } = require('@playwright/test');

// The app's own update over the paired link (#1274): on a phone that is not on USB, the status line's update notice
// becomes a button that asks the Android bridge to fetch the app from the agent. The bridge is faked here, before
// main.js builds it, so it comes from an init script; the demo's state carries the pending update.
async function panel(page, { route, bridge = true }) {
  await page.addInitScript(({ route, bridge }) => {
    window.__demoUpdate = { latest: '9.9.9', app: true, agent: false };
    window.__updates = 0;
    window.Android = { transport: () => route };
    if (bridge) window.Android.updateApp = () => { window.__updates++; };
    localStorage.setItem('pb-demo-config', JSON.stringify({ night: { enabled: false }, shortcuts: [],
      pages: [{ id: 'home', title: 'Home', enabled: true, widgets: [{ id: 'c', type: 'clock', x: 0, y: 0, w: 12, h: 6, options: {} }] }] }));
  }, { route, bridge });
  await page.goto('/panel/');
  return page.locator('.status .upd');
}

test('over Wi-Fi a tap on the update notice asks the phone to update itself', async ({ page }) => {
  const errors = []; page.on('pageerror', (e) => errors.push(String(e)));
  const upd = await panel(page, { route: 'wifi' });
  // rich() draws the ⬆ as an icon, so the text starts with its space
  await expect(upd).toHaveText(' 9.9.9: tap to update');
  await expect(upd).toHaveClass(/tap/);
  await upd.click();
  await expect.poll(() => page.evaluate(() => window.__updates)).toBe(1);

  // the phone's progress replaces the notice while it lasts, and a failure says what to do
  await page.evaluate(() => window.onAppUpdate('downloading'));
  await expect(upd).toHaveText(' Getting the update from the computer…');
  await page.evaluate(() => window.onAppUpdate('failed'));
  await expect(upd).toHaveText(' 9.9.9: tap to update');
  await expect(page.locator('#toast')).toContainText('The app update failed');
  expect(errors).toEqual([]);
});

test('an app without the bridge call still says to plug in USB, and USB keeps the plain notice', async ({ page, context }) => {
  const upd = await panel(page, { route: 'wifi', bridge: false });
  await expect(upd).toHaveText(' 9.9.9: plug in USB to update');
  await expect(upd).not.toHaveClass(/tap/);

  const usb = await panel(await context.newPage(), { route: 'usb' });
  await expect(usb).toHaveText(' 9.9.9 available');
  await expect(usb).not.toHaveClass(/tap/);
});
