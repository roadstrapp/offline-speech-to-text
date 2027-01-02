# TinyASR

Copy of `src/`, `LICENSE` and `Cargo.toml` from https://github.com/dkaraush/tinyasr at commit
`c2e03f26442ab2e4b9e14c3919a85eede2f86d84` (Apache-2.0).

`src/piece.rs`, exported from `src/lib.rs`, recognizes one bounded piece of audio without
the voice activity model.

`src/model.rs` backports the RNN-T decoding fix from [TinyASR #92](https://github.com/dkaraush/tinyasr/pull/92)
at commit `8cdeb47043355b4f6531887317f77de45cca6c10`. It keeps greedy output when beam
search dropped most of the text.
