#!/usr/bin/env python3
"""Private TCP relay for demonstrating loss of the application's DB connection."""
import argparse
import asyncio


async def forward(reader, writer):
    while True:
        chunk = await reader.read(65536)
        if not chunk:
            return
        writer.write(chunk)
        await writer.drain()


async def handle(client_reader, client_writer, host, port):
    upstream_writer = None
    tasks = []
    try:
        upstream_reader, upstream_writer = await asyncio.open_connection(host, port)
        tasks = [asyncio.create_task(forward(client_reader, upstream_writer)),
                 asyncio.create_task(forward(upstream_reader, client_writer))]
        await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
    except OSError as error:
        print(f'DB relay: upstream unavailable ({type(error).__name__})', flush=True)
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        for writer in (client_writer, upstream_writer):
            if writer is not None:
                writer.close()
                try:
                    await writer.wait_closed()
                except OSError:
                    pass


async def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--listen-port', type=int, default=25432)
    parser.add_argument('--upstream-host', default='pg')
    parser.add_argument('--upstream-port', type=int, default=5432)
    args = parser.parse_args()
    server = await asyncio.start_server(
        lambda reader, writer: handle(reader, writer, args.upstream_host, args.upstream_port),
        '127.0.0.1', args.listen_port)
    print(f'DB relay: 127.0.0.1:{args.listen_port} -> {args.upstream_host}:{args.upstream_port}', flush=True)
    async with server:
        await server.serve_forever()


if __name__ == '__main__':
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
