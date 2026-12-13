#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""外科式替换 fat jar 里的单个条目（class / 静态资源 / 配置）。

为什么需要它
------------
`mvn package` 打的是**整个工作区**。当仓库里同时有多条并行工作线时，
全量包会把别人未完成、未验证的改动一起带上线 —— 这不是理论风险：
2026-12-12 就出现过「并行会话重跑 npm build 清空 dist」和「热修包与全量包混投」
两次事故。本脚本只改你指定的那一个条目，其余 590+ 条目原样搬运，
因此发布的语义是「线上版本 + 我这一处」，可精确回滚。

用法
----
    # 服务器上执行
    python3 hotfix_jar_replace.py \
        --jar /main/app/dist/app/time-bucket-demo.jar \
        --out /tmp/hotfix.jar \
        --entry BOOT-INF/classes/com/wms/analytics/api/CameraDashboardController.class \
        --file /tmp/CameraDashboardController.class

    # 随后交给 deploy_jar.sh 做备份 / 健康检查 / 自动回滚
    sudo bash /main/app/dist/scripts/deploy_jar.sh /tmp/hotfix.jar

设计约束
--------
* 条目顺序、目录条目、压缩标志全部沿用源 jar，避免改变 classpath 扫描顺序；
* 写入前先 `testzip()` 校验源 jar，写完后再次校验产物；
* 产物条目数与源一致（替换是 1:1，不新增也不丢弃）。
"""
import argparse
import os
import sys
import zipfile


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--jar', required=True, help='源 fat jar')
    ap.add_argument('--out', required=True, help='输出 jar（不要与 --jar 相同）')
    ap.add_argument('--entry', required=True, help='jar 内条目路径（如 BOOT-INF/classes/...）')
    ap.add_argument('--file', required=True, help='用来替换的本地文件')
    args = ap.parse_args()

    if os.path.abspath(args.jar) == os.path.abspath(args.out):
        sys.exit('--out 不能与 --jar 相同（保留原件才能回滚）')
    if not os.path.isfile(args.jar):
        sys.exit('源 jar 不存在: ' + args.jar)
    if not os.path.isfile(args.file):
        sys.exit('替换文件不存在: ' + args.file)

    new_size = os.path.getsize(args.file)

    with zipfile.ZipFile(args.jar) as zin:
        bad = zin.testzip()
        if bad:
            sys.exit('源 jar 已损坏（首个坏条目 %s）' % bad)
        entries = zin.infolist()
        names = {e.filename for e in entries}
        if args.entry not in names:
            sys.exit('源 jar 中没有条目 %s\n（fat jar 的 class 路径通常以 BOOT-INF/classes/ 开头）'
                     % args.entry)

        replaced = False
        with zipfile.ZipFile(args.out, 'w', zipfile.ZIP_DEFLATED) as zout:
            for info in entries:
                if info.filename == args.entry:
                    # 用源条目的元数据，只把内容换成新文件
                    zout.writestr(info, open(args.file, 'rb').read())
                    replaced = True
                else:
                    zout.writestr(info, zin.read(info.filename))

    if not replaced:
        sys.exit('替换未发生（内部错误）')

    with zipfile.ZipFile(args.out) as zout:
        bad = zout.testzip()
        if bad:
            sys.exit('产物 jar 校验失败（首个坏条目 %s）' % bad)
        out_entries = zout.namelist()
        if len(out_entries) != len(entries):
            sys.exit('条目数不一致：源 %d → 产物 %d' % (len(entries), len(out_entries)))
        size_in_jar = zout.getinfo(args.entry).file_size
        if size_in_jar != new_size:
            sys.exit('条目大小不符：期望 %d，实际 %d' % (new_size, size_in_jar))

    print('源 jar      : %s (%d 字节, %d 条目)' % (args.jar, os.path.getsize(args.jar), len(entries)))
    print('替换条目    : %s (%d 字节)' % (args.entry, new_size))
    print('产物 jar    : %s (%d 字节, %d 条目)' % (args.out, os.path.getsize(args.out), len(out_entries)))
    print('其中 static : %d 条目' % len([n for n in out_entries if n.startswith('BOOT-INF/classes/static/')]))
    print('✓ 校验通过（CRC / 条目数 / 条目大小）')


if __name__ == '__main__':
    main()
