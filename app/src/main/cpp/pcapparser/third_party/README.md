# 解析器第三方源码

Android 构建直接编译本目录的源码。CMake 在构建目录中生成 libtins 配置头和静态库中间产物。Android 使用系统的 libz 和 NDK 工具链。Linux 主机使用系统的动态 libcrypto 3 和 libz，其他四项与 Android 共用源码。

## 版本和范围

| 目录 | 上游版本 | 保留内容 | 许可说明 |
| --- | --- | --- | --- |
| openssl | 3.5.10 | android-arm64 的 libcrypto 子集，含生成的 C、头文件和汇编源码 | [Apache-2.0](openssl/LICENSE.txt) |
| sqlite | 3.53.3 | sqlite3.c 和 sqlite3.h，启用 FTS5 | 源文件内的公有领域声明 |
| json | nlohmann/json 3.12.0 | 单头文件 nlohmann/json.hpp | [MIT](json/LICENSE.MIT) |
| libtins | 4.5 | 解析器使用的 C++ 源文件、头文件和配置模板 | [BSD-2-Clause](libtins/LICENSE) |
| picohttpparser | dd573d8fa9264c646a400e96ce9f07dea6f156e4 | picohttpparser.c 和 picohttpparser.h | 源文件内的 MIT 许可 |

## 源码包校验

以下地址和 SHA-256 来自本模块原先锁定的源码包。日常构建不访问这些地址。

```text
809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03  https://www.openssl.org/source/openssl-3.5.10.tar.gz
646421e12aac110282ef8cc68f1a62d4bb15fc7b8f09da0b53e29ee690500431  https://www.sqlite.org/2026/sqlite-amalgamation-3530300.zip
42f6e95cad6ec532fd372391373363b62a14af6d771056dbfc86160e6dfff7aa  https://github.com/nlohmann/json/releases/download/v3.12.0/json.tar.xz
6ff5fe1ada10daef8538743dccb9c9b3e19d05d028ffdc24838e62ff3fc55841  https://github.com/mfontanini/libtins/archive/refs/tags/v4.5.tar.gz
242e0de712cbaf326a507028101916ab8310b34fd4eef112339c71fcbb02a753  https://codeload.github.com/h2o/picohttpparser/tar.gz/dd573d8fa9264c646a400e96ce9f07dea6f156e4
```

## 更新 Android 的 OpenSSL 源码

在独立构建目录使用原版 OpenSSL 和 NDK r27c 生成 ARM64 源文件。环境变量 ANDROID_NDK_ROOT 指向 NDK 根目录，PATH 包含 NDK 的 LLVM 工具目录。生成步骤只在更新第三方源码时使用。

```sh
export SOURCE_DATE_EPOCH=1796083200
perl /path/to/openssl-3.5.10/Configure android-arm64 -D__ANDROID_API__=24 \
    no-shared no-tests no-apps no-docs no-module no-pinshared no-ssl no-tls \
    no-dtls no-quic no-engine no-dso no-autoload-config no-comp no-cms \
    no-ts no-cmp no-ocsp no-srp no-srtp no-dgram no-http no-sock no-async \
    no-ui-console no-err no-aria no-bf no-blake2 no-camellia no-cast \
    no-chacha no-des no-dh no-dsa no-ec no-gost no-idea no-md4 no-mdc2 \
    no-ocb no-poly1305 no-rc2 no-rmd160 no-scrypt no-seed no-siphash no-sm2 \
    no-sm3 no-sm4 no-whirlpool no-argon2 no-ml-dsa no-ml-kem no-slh-dsa \
    no-ct no-siv no-filenames no-legacy no-thread-pool -fPIC -Oz \
    -ffunction-sections -fdata-sections
make build_generated
make libcrypto.a
```

以 libcrypto.a 的编译命令为准，按汇编宏分组列出 [sources.cmake](openssl/sources.cmake) 中的编译单元。根据 Android 链接器的 `--why-extract` 记录筛选实际使用的对象，并根据编译依赖保留对应的源码、头文件和被包含的片段。保留上游相对路径及许可证。汇编文件由上游脚本生成，随后由 NDK 从源码编译。libtins 的源文件列表取 Android 和 Linux 主机链接所需文件的并集。
