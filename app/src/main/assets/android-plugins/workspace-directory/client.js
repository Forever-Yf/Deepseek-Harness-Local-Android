// DSH 0.4 supplies the Web picker, but the four workspace owners look for
// directoryFlow slots registered by the auto backend. Android pins browse.
window.__ModuleLoader__.load({
  id: "dsh-android-workspace-directory",
  factory: () => {
    const outlets = [
      "conversation.hero.workspace.directoryFlow",
      "sidebar.workspaces.directoryFlow",
      "workspace.picker.directoryFlow",
      "workspace.dialogs.directoryFlow",
    ];

    function forward(name) {
      return function DirectoryOutlet({ renderFactorySlot, open, busy, onPicked, onCancel, onError }) {
        return renderFactorySlot(name, { open, busy, onPicked, onCancel, onError }, { fallback: null });
      };
    }

    function apply({ slots }) {
      // An explicitly configured auto backend owns its own routing and access checks.
      const kind = globalThis.__DSH_DIRECTORY_PICKER_BACKEND__?.kind;
      if (kind === "native" || kind === "browse") return;
      slots.registerFactory(
        { name: "directory.browser", scope: "root", inject: () => ({}) },
        forward("directory.browser.web"),
      );
      const outlet = forward("directory.browser");
      for (const name of outlets) {
        slots.inject(name, () => slots.register({ name }, outlet));
      }
    }

    return { apply, inject: ["slots"] };
  },
});
