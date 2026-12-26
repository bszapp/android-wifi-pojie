#include "pcapparser.h"
#include <cstddef>

namespace {
using Initializer = void (*)(int, char **, char **);
using Finalizer = void (*)();
struct Structors {
    Initializer *preinit;
    Initializer *init;
    Finalizer *fini;
    size_t preinit_count;
    size_t init_count;
    size_t fini_count;
};
__attribute__((section(".interp"), used, retain)) const char interpreter[] = "/system/bin/linker64";
int launch(int argc, char **argv, char **) { return pcapparser_run_cli(argc, argv); }
}
extern "C" __attribute__((noreturn)) void __libc_init(void *, void (*)(), int (*)(int, char **, char **), const Structors *);
extern "C" __attribute__((noreturn, visibility("hidden"))) void pcapparser_android_init(void *arguments) {
    static const Structors structors{};
    __libc_init(arguments, nullptr, launch, &structors);
}
