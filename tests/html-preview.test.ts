import { describe, expect, it } from "vitest";
import type { IDEFile } from "../lib/ide-model";
import { buildHtmlPreview, projectPreviewEntry } from "../lib/html-preview";

const file = (name: string, content = `content for ${name}`): IDEFile => ({
  name,
  content,
  updatedAt: 0,
});

describe("buildHtmlPreview", () => {
  it.each([
    ["index.html", "<h1>HTML</h1>"],
    ["styles.css", "body{color:red}"],
    ["README.md", "# Markdown"],
    ["data.json", '{"ok":true}'],
  ])("builds a graphical preview for %s", (name, content) => {
    const html = buildHtmlPreview(file(name, content), [file(name, content)]);
    expect(html).toContain("<!doctype html>");
    expect(html).toContain("Content-Security-Policy");
    expect(html).not.toBe("");
  });

  it.each([
    "main.js",
    "app.ts",
    "App.jsx",
    "screen.tsx",
    "main.py",
    "notes.txt",
  ])("builds a graphical preview for %s", (name) => {
    const source = name === "notes.txt" ? "<script>alert('x')</script>" : name === "main.py" ? "print('ok')" : name.endsWith(".tsx") || name.endsWith(".jsx") ? "export default function App(){return <h1>app</h1>}" : "export default function App(){return 'app'}";
    const html = buildHtmlPreview(file(name, source), [file(name, source)]);
    expect(html).toContain("<!doctype html>");
    if (name === "notes.txt") expect(html).toContain("&lt;script&gt;");
    if (name !== "notes.txt") {
      expect(html).toContain("<script type=\"module\">");
      expect(html).toContain("runtime-output");
      if (name !== "main.py") expect(html).toContain("export default");
    }
  });

  it("applies a project stylesheet to HTML and permits external libraries", () => {
    const html = buildHtmlPreview(file("index.html", "<main>hello</main>"), [
      file("index.html", "<main>hello</main>"),
      file("styles.css", "main{color:red}"),
    ]);
    expect(html).toContain("main{color:red}");
    expect(html).toContain("connect-src https:");
    expect(html).toContain("script-src 'self' 'unsafe-inline' 'unsafe-eval' https:");
  });

  it("loads every project stylesheet and script into an HTML preview", () => {
    const html = buildHtmlPreview(file("index.html", "<main id=app></main>"), [
      file("index.html", "<main id=app></main>"),
      file("base.css", ".base{color:red}"),
      file("mobile.css", ".mobile{display:block}"),
      file("main.js", "document.body.dataset.main='yes'"),
      file("helpers.js", "window.helperLoaded=true"),
    ]);
    expect(html).toContain(".base{color:red}");
    expect(html).toContain(".mobile{display:block}");
    expect(html).toContain("document.body.dataset.main");
    expect(html).toContain("window.helperLoaded");
  });

  it("applies project CSS to the app-component preview without mixing Python into browser source", () => {
    const html = buildHtmlPreview(file("App.jsx", "export default function App(){return <h1 className=\"screen\">hello</h1>}"), [
      file("App.jsx", "export default function App(){return <h1 className=\"screen\">hello</h1>}"),
      file("styles.css", ".screen{color:rebeccapurple}"),
      file("helper.js", "export function helper(){return 1}"),
      file("main.py", "print('should not be bundled')"),
    ]);
    expect(html).toContain(".screen{color:rebeccapurple}");
    expect(html).toContain("export default function App");
    expect(html).toContain("function helper");
    expect(html).not.toContain("should not be bundled");
  });

  it("uses the React app as the project entry and bundles its imported component and every project stylesheet", () => {
    const files = [
      file("App.jsx", "import Card from './Card'; import './theme.css'; export default function App(){return <Card/>}"),
      file("Card.jsx", "export default function Card(){return <h1>built from multiple files</h1>}"),
      file("theme.css", ".card{color:cyan}"),
      file("extra.css", ".screen{display:grid}"),
      file("main.py", "print('not the web app')"),
      file("ide.project.json", JSON.stringify({ version: 1, entry: "main.py", files: { "App.jsx": { role: "runtime" }, "Card.jsx": { role: "runtime" }, "theme.css": { role: "style" }, "main.py": { role: "runtime" } }, bindings: [] })),
      file("README.md", "project docs"),
    ];
    const entry = projectPreviewEntry(files, files[4]);
    expect(entry.name).toBe("App.jsx");
    const html = buildHtmlPreview(entry, files);
    expect(html).toContain("Card.jsx");
    expect(html).toContain("import Card from './Card'");
    expect(html).toContain(".card{color:cyan}");
    expect(html).toContain(".screen{display:grid}");
    expect(html).not.toContain("not the web app");
    expect(html).not.toContain("project docs");
  });

  it("maps bare React and third-party package imports for the browser module runtime", () => {
    const html = buildHtmlPreview(file("App.jsx", "import React from 'react'; import { Button } from 'some-ui'; export default function App(){return <Button/>}"), [
      file("App.jsx", "import React from 'react'; import { Button } from 'some-ui'; export default function App(){return <Button/>}"),
    ]);
    expect(html).toContain('<script type="importmap">');
    expect(html).toContain('"react":"https://esm.sh/react@19.2.3"');
    expect(html).toContain('"react-dom/client":"https://esm.sh/react-dom@19.2.3/client?external=react"');
    expect(html).toContain('"some-ui":"https://esm.sh/some-ui"');
  });

  it("selects a language-native compiler for Python, TypeScript, and JSX", () => {
    expect(buildHtmlPreview(file("main.py", "print('ok')"), [])).toContain("pyodide");
    expect(buildHtmlPreview(file("main.ts", "const value: number = 1"), [])).toContain("language\":\"TypeScript");
    expect(buildHtmlPreview(file("App.tsx", "export default () => <h1>ok</h1>"), [])).toContain("babel/standalone");
  });
});
