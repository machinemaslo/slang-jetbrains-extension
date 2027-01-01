# Project target requirements

Create `slang-targets.json` in the project root to restrict declarations in
compiler output. For example, this policy allows WGSL `enable f16;`, rejects
every WGSL `requires` feature, and accepts two exact PTX architectures:

```json
{
  "wgsl": {
    "enable": ["f16"],
    "requires": []
  },
  "ptx": {
    ".target": ["sm_75", "sm_90a"]
  },
  "llvm-shader-ir": {
    "target triple": ["x86_64-pc-linux-gnu"]
  },
  "spirv": {
    "OpCapability": ["1", "9"],
    "OpExtension": ["SPV_KHR_16bit_storage"]
  },
  "spirv-asm": {
    "OpCapability": ["Shader", "Float16"],
    "OpExtension": ["SPV_KHR_16bit_storage"]
  }
}
```

Each array lists allowed values. Omit a field or a target to leave it
unrestricted. An empty array rejects every observed value for that field.
Allowed values need not appear. Comparisons are exact and case-sensitive:
`sm_90` does not include `sm_90a`. The checker never queries a device,
orders architectures, or derives support from a compiler profile.

## Format and limits

Use strict UTF-8 JSON up to 65,536 bytes. The example shows all supported
target and field keys. Objects must be nonempty. Unknown or duplicate keys,
comments, trailing data, or invalid entries invalidate the entire policy.
Each array accepts up to 256 distinct strings of at most 128 ASCII characters.

- WGSL names and SPIR-V assembly capabilities are identifiers made of letters,
  digits and underscores, starting with a letter or underscore. List each
  name in a comma-separated WGSL directive separately.
- PTX uses `sm_`, two or three digits and an optional `a` or `f` suffix.
  Additional `.target` options are ignored.
- LLVM triples start with a letter, digit or underscore and may also contain
  periods and hyphens.
- Binary SPIR-V capabilities use decimal enumerants as strings (one to nine
  digits, no leading zeros). For example, `"1"` means `Shader` and `"9"`
  means `Float16`. Assembly uses the emitted spelling. Both formats use
  `SPV_` extension names with letters, digits and underscores.

## Evidence

Checks read the first 64 KiB of the selected compiler artifact. They inspect
WGSL module directives, a PTX `.target` following `.version`, a single LLVM
`target triple` line, or the initial SPIR-V capability and extension section.
They report each distinct disallowed field and value once, up to 16 warnings per build. Missing files,
unrecognized headers and absent declarations supply no evidence. A clean
result cannot establish module validity or runtime compatibility.
