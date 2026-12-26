.text
.align 2
.global pcapparser_android_start
.hidden pcapparser_android_start
.type pcapparser_android_start, %function
pcapparser_android_start:
    mov x0, sp
    b pcapparser_android_init
.size pcapparser_android_start, .-pcapparser_android_start
.section .note.GNU-stack,"",%progbits
