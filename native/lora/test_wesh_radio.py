import unittest
from wesh_radio import Receiver, fragments, armor, unpack, MAX_BYTES

class RadioTest(unittest.TestCase):
    def test_reverse_and_duplicate(self):
        data = bytes([4]) + b'abc' * 240
        parts = list(fragments(data))
        receiver = Receiver()
        self.assertIsNone(receiver.receive(parts[-1]))
        self.assertIsNone(receiver.receive(parts[-1]))
        for p in reversed(parts[1:-1]):
            self.assertIsNone(receiver.receive(p))
        self.assertEqual(receiver.receive(parts[0]), armor(data))

    def test_corrupt(self):
        data = b'\x01'+b'A'*300
        parts = list(fragments(data))
        receiver = Receiver()
        for p in parts[:-1]:
            self.assertIsNone(receiver.receive(p))
        self.assertIsNone(receiver.receive(parts[-1][:-1]+b'B'))

    def test_bound_and_expiry(self):
        data=b'\x00'+b'a'*(MAX_BYTES-1)
        parts=list(fragments(data))
        clock=[0]
        receiver=Receiver(lambda: clock[0])
        receiver.receive(parts[0])
        clock[0]=3601
        for p in parts[1:]:
            self.assertIsNone(receiver.receive(p))
        self.assertEqual(receiver.receive(parts[0]),armor(data))
        with self.assertRaises(ValueError):
            list(fragments(data+b'x'))

    def test_invalid_armor(self):
        for value in ['not wesh','WESH1:???','WESH1:CAQ=']:
            with self.assertRaises(ValueError):
                unpack(value)

if __name__ == '__main__':
    unittest.main()
