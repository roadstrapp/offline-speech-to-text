# TinyASR

Copy of `src/`, `LICENSE` and `Cargo.toml` from https://github.com/dkaraush/tinyasr at commit
`c2e03f26442ab2e4b9e14c3919a85eede2f86d84` (Apache-2.0).

Local change: `src/piece.rs`, exported from `src/lib.rs`, recognizes one bounded piece of audio
without the voice activity model. A blank line at the end of `src/lid/gemm.rs` is removed. Nothing else differs from
upstream.
