# Forward declaration navigation

Open these files in the **Run Plugin** playground with `slangd` running. Click the gutter icon beside a forward declaration to jump to its body, then click the icon beside the body to jump back.

- [`same_file.slang`](same_file.slang): Try both `adjust` overloads and the generic `identity` function. The `float` overload uses a type alias in its declaration, and `identity` spells its constraint differently on each side. The two `disconnected` functions are in different scopes and should have no gutter icons.
- [`surfaces.slang`](surfaces.slang): Try both `tint` overloads. Their bodies are in [`surface-implementation.slang`](surface-implementation.slang), which is pulled in through `__include`. The gutter icons should work in both files.
