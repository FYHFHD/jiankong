# 自检 / Mock 测试说明

这些测试不依赖真机，用本机 JVM + Python mock adbd 覆盖临时 RSA 密钥认证、ADB 协议与基础 shell/push 流程。

## 临时密钥 3 轮认证测试

前置：已用 `scripts/build.sh` 或手工 javac 编译出 `client` 的测试 class 目录（`MainActivity`/`SelfAdb` 及测试类），并安装 Python 依赖 `cryptography`。

```bash
python3 tests/selftest/fresh_auth_mock.py <classes_dir> <java_bin> 3
```

期望：输出 `FRESH_KEY_AUTH_TEST PASS`，三轮使用三个不同的公钥指纹，`errors=[]`。

## 单机 ADB mock（可选）

```bash
python3 tests/selftest/mock_adbd_single.py --help
```

`AuthCheck.java` 与 `FullCheck.java` 为对应 Java 检查入口，需和 `SelfAdb.java` 一同编译后运行。
