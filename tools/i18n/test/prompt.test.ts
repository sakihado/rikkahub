import { expect, test } from "bun:test";
import { loadConfig } from "../src/config";
import { Translator } from "../src/translator";

test("glossary is appended to the prompt", () => {
  const config = loadConfig();
  const translator = new Translator(config);
  const entries = new Map([["system_prompt", "System Prompt"]]);
  expect(config.source.code).toBe("values");
  expect(config.targets.map((lang) => lang.code)).toEqual(["values-zh"]);
  const [chinese] = config.targets;
  const prompt = translator.buildPrompt(entries, chinese);
  expect(prompt).toContain(`Glossary for ${chinese.name}`);
  expect(prompt).toContain("提示词");
  expect(prompt).toContain('"system_prompt": "System Prompt"');

  const withoutGlossary = translator.buildPrompt(entries, { ...chinese, glossary: {} });
  expect(withoutGlossary).not.toContain("Glossary");
});
