# Builds libcfb8decrypt.so for the platform it is asked for, see build.sh. gcc:14-bookworm, by digest, so that the bytes are always the same.
FROM gcc@sha256:5e927c284bf55a7dc796262e311a0703344f62f41f5621eb56843111b1d37e15 AS build
ARG TARGETARCH
COPY cfb8_decrypt.c /src/
WORKDIR /src
RUN --network=none case $TARGETARCH in amd64) cpu="-maes" ;; arm64) cpu="-march=armv8-a+aes" ;; *) exit 1 ;; esac \
 && gcc -std=gnu11 -O3 $cpu -fPIC -shared -ffreestanding -fno-builtin -fno-tree-loop-distribute-patterns -fno-stack-protector -fvisibility=hidden \
    -Wall -Wextra -Wno-unused-parameter -Werror -nostdlib -Wl,--build-id=none -Wl,-z,noexecstack -s -o libcfb8decrypt.so cfb8_decrypt.c \
 && ! readelf -d libcfb8decrypt.so | grep NEEDED \
 && ! nm -D --undefined-only libcfb8decrypt.so | grep -v ' w getauxval$'
FROM scratch
COPY --from=build /src/libcfb8decrypt.so /
