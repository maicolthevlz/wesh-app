"""WESH encrypted envelope bridge to a USB Meshtastic radio. No plaintext chat access."""
import argparse
import base64
import hashlib
import struct
import time
import sys

MAGIC = b'WR1'
CHUNK = 140
HEADER = struct.Struct('!3s16sHH')
MAX_BYTES = 16385
MAX_CHUNKS = (MAX_BYTES + CHUNK - 1) // CHUNK

def unpack(armor):
    if not armor.startswith('WESH1:') or len(armor) > 22000:
        raise ValueError('Invalid WESH armor')
    data = base64.b64decode(armor[6:], validate=True)
    if not 2 <= len(data) <= MAX_BYTES or data[0] > 7:
        raise ValueError('Invalid envelope')
    return data

def armor(data):
    return 'WESH1:' + base64.b64encode(data).decode('ascii')

def fragments(data):
    unpack(armor(data))
    digest = hashlib.sha256(data).digest()[:16]
    count = (len(data) + CHUNK - 1) // CHUNK
    for index in range(count):
        yield HEADER.pack(MAGIC, digest, index, count) + data[index*CHUNK:(index+1)*CHUNK]

class Receiver:
    def __init__(self, clock=time.monotonic):
        self.pending = {}
        self.clock = clock

    def receive(self, packet):
        now = self.clock()
        self.pending = {k:v for k,v in self.pending.items() if now-v[0] < 3600}
        if not HEADER.size < len(packet) <= HEADER.size+CHUNK:
            return None
        magic, digest, index, count = HEADER.unpack_from(packet)
        if magic != MAGIC or not 0 <= index < count <= MAX_CHUNKS:
            return None
        part = packet[HEADER.size:]
        if index < count-1 and len(part) != CHUNK:
            return None
        if digest not in self.pending:
            if len(self.pending) >= 16:
                return None
            self.pending[digest] = (now,count,{})
        _, expected, parts = self.pending[digest]
        if expected != count or (index in parts and parts[index] != part):
            return None
        parts[index] = part
        if len(parts) != count:
            return None
        del self.pending[digest]
        data = b''.join(parts[i] for i in range(count))
        if not 2 <= len(data) <= MAX_BYTES or data[0] > 7 or hashlib.sha256(data).digest()[:16] != digest:
            return None
        return armor(data)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['send','receive'])
    parser.add_argument('--port', required=True, help='COM3 or /dev/ttyUSB0')
    parser.add_argument('--channel', type=int, required=True)
    parser.add_argument('--destination', help='Meshtastic node ID (e.g. !12345678), required for send')
    parser.add_argument('--interval', type=float, default=30, help='Seconds between fragments, minimum 30. Increase for regional airtime limits.')
    args = parser.parse_args()
    if not 0 <= args.channel <= 7 or args.interval < 30:
        parser.error('Invalid channel or interval')
    if args.mode == 'send':
        if not args.destination or not args.destination.startswith('!') or len(args.destination) != 9:
            parser.error('Specify the receiving radio node ID; broadcast is disabled')
        int(args.destination[1:],16)
        data = unpack(sys.stdin.readline(22001).strip())
    from meshtastic.serial_interface import SerialInterface
    from meshtastic.protobuf import portnums_pb2
    from pubsub import pub
    receiver = Receiver()
    def on_receive(packet, interface):
        decoded = packet.get('decoded', {})
        if packet.get('channel', 0) != args.channel:
            return
        payload = decoded.get('payload')
        if decoded.get('portnum') != 'PRIVATE_APP' or not isinstance(payload, bytes):
            return
        result = receiver.receive(payload)
        if result:
            print(result, flush=True)
    if args.mode == 'receive':
        pub.subscribe(on_receive, 'meshtastic.receive.data.PRIVATE_APP')
    interface = SerialInterface(devPath=args.port)
    try:
        if args.mode == 'send':
            packets = list(fragments(data))
            for i, fragment in enumerate(packets):
                interface.sendData(fragment, destinationId=args.destination,
                                   portNum=portnums_pb2.PortNum.PRIVATE_APP,
                                   channelIndex=args.channel, wantAck=False)
                print(f'Fragment {i+1}/{len(packets)} submitted; not a delivery receipt.', file=sys.stderr)
                time.sleep(args.interval)
        else:
            print('Listening. Paste completed WESH1 lines into WESH.', file=sys.stderr)
            while True:
                time.sleep(1)
    except KeyboardInterrupt:
        pass
    finally:
        interface.close()
        if args.mode == 'receive':
            pub.unsubscribe(on_receive, 'meshtastic.receive.data.PRIVATE_APP')

if __name__ == '__main__':
    main()
