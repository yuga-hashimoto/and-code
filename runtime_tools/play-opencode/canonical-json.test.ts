import { expect, test } from "bun:test"
import { canonicalJson } from "./canonical-json"

test("catalog ordering is independent of insertion order, including nested objects", () => {
  const a = { z: { y: 9, x: 8 }, a: [{ b: 2, a: 1 }, 0] }
  const b = { a: [{ a: 1, b: 2 }, 0], z: { x: 8, y: 9 } }
  expect(canonicalJson(a)).toBe(canonicalJson(b))
  expect(JSON.parse(canonicalJson(a))).toEqual(a)
})

test("model arrays retain order and strings and non-ascii keys are preserved", () => {
  const values = { "モデル": ["B", "A"], Ź: "円", z: null, a: false }
  expect(canonicalJson(values)).toBe('{"a":false,"z":null,"Ź":"円","モデル":["B","A"]}')
})
