//go:build noassets

package bridge

// Fuzz targets (docs/verification.md, "Fuzzing"). Their seeds and every saved
// finding in testdata/fuzz run as ordinary tests; dev/fuzz-engine.sh searches
// for new inputs.

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	iofs "io/fs"
	"os"
	"path"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
	"unicode/utf8"

	"github.com/syncthing/syncthing/lib/discover"
	"github.com/syncthing/syncthing/lib/fs"
	"github.com/syncthing/syncthing/lib/ignore"
	"github.com/syncthing/syncthing/lib/protocol"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/reflect/protodesc"
	"google.golang.org/protobuf/reflect/protoreflect"
	"google.golang.org/protobuf/types/descriptorpb"
	"google.golang.org/protobuf/types/dynamicpb"
)

// While a change runs, the folder is send-only, so a path that is unignored
// and absent on the phone is announced as deleted. Syncthing's own matcher must
// take exactly the change's paths out of "*", for every change the bridge
// accepts.
func FuzzIgnoreLines(f *testing.F) {
	f.Add(uint8(0), "", "new.bin", "", "other.bin")
	f.Add(uint8(1), "[1080p] x {1}.mkv", "a*b?.bin", "", "[1080p] y {1}.mkv")
	f.Add(uint8(2), `(?i)a/!b/#include c`, "", "", "(?i)A/!b/#include c")
	f.Add(uint8(3), "dir", "moved/dir", "f\nsub/g[1]", "dir/other")
	f.Add(uint8(4), "dir", "", "f\nsub/deep/g", "dir/sub/deep")
	f.Add(uint8(0), "", "cafe\u0301.txt", "", "other")
	f.Add(uint8(0), "", "~syncthing~notes.txt", "", "other")
	f.Add(uint8(3), "~syncthing~d", "dir", "f\n.syncthing.e/g", "~syncthing~d/h")
	f.Fuzz(func(t *testing.T, kind uint8, from, to, names, probe string) {
		req := changeRequest{Kind: []string{"new", "rename", "delete", "rename", "delete"}[kind%5], From: from, To: to, Directory: kind%5 > 2}
		if req.Directory {
			for _, name := range strings.Split(names, "\n") {
				if !iofs.ValidPath(name) {
					t.Skip()
				}
				req.Files = append(req.Files, changeFile{Name: name, Source: "/library/copy"})
				for _, d := range ancestors(name) {
					if !slices.Contains(req.Dirs, d) {
						req.Dirs = append(req.Dirs, d)
					}
				}
			}
		}
		// Syncthing's glob library panics on invalid UTF-8, which no path in the index has.
		// Every rune adds two probes, so the length keeps an input far below Go's limit of 10 seconds.
		if len(from)+len(to)+len(names) > 400 || !utf8.ValidString(probe) || validChange(req) != nil {
			t.Skip()
		}
		var files []string
		for _, it := range req.items() {
			files = append(files, it.paths()...)
		}
		old, made := req.dirs()
		dirs := changeDirs(files, append(old, made...))
		lines := ignoreLines(files, dirs)
		matcher := ignore.New(fs.NewFilesystem(fs.FilesystemTypeFake, t.Name()))
		if err := matcher.Parse(strings.NewReader(strings.Join(lines, "\n")+"\n"), ".stignore"); err != nil {
			t.Fatalf("Syncthing refused %q: %v", lines, err)
		}
		listed := append(slices.Clone(files), dirs...)
		for _, p := range listed {
			// Syncthing goes into a folder with a temporary name before it asks the matcher.
			if matcher.Match(p).IsIgnored() && !(slices.Contains(dirs, p) && fs.IsTemporary(p)) {
				t.Errorf("%q is part of the change and stays ignored by %q", p, lines)
			}
		}
		probes := []string{probe}
		for _, p := range listed {
			dir, base := path.Split(p)
			probes = append(probes, p+"x", "x"+p, dir+"x"+base, dir+"x", "x/"+p, strings.ToUpper(p), strings.ToLower(p), base)
			for i, r := range p {
				probes = append(probes, p[:i]+"x"+p[i+len(string(r)):], p[:i]+p[i+len(string(r)):])
			}
		}
		for _, d := range dirs {
			probes = append(probes, d+"/x", d+"/x/y")
		}
		for _, p := range probes {
			// Nothing lies below a path that is a file on the phone and the computers.
			below := slices.ContainsFunc(files, func(file string) bool { return isUnder(p, file) })
			if fs.IsInternal(p) || p == "." || !filepath.IsLocal(p) || path.Clean(p) != p || below || slices.Contains(dirs, p) {
				continue
			}
			if !matcher.Match(p).IsIgnored() {
				t.Errorf("%q is not part of the change and is unignored by %q", p, lines)
			}
		}
	})
}

// A part of a download goes through batches, kills at any point, damage to the
// part and damage to its bitmap, for any name. A block counts as verified only
// with its indexed bytes on disk. After a kill every checkpointed block stays
// verified, and only the batch in flight is read again.
func FuzzPartialFile(f *testing.F) {
	f.Add("movie", []byte{0, 3, 1, 0, 2, 0x82, 2, 0x41, 3, 9, 4, 5, 6, 1, 7, 0})
	f.Add(strings.Repeat("long directory/", 90)+"<&>.mkv", []byte{0, 5, 2, 0x81, 0, 2, 2, 0})
	f.Fuzz(func(t *testing.T, name string, ops []byte) {
		// The names Syncthing's index can hold, and enough steps to interleave.
		if name == "" || len(name) > 4096 || strings.ToValidUTF8(name, "") != name || len(ops) > 64 {
			t.Skip()
		}
		const blocks, blockSize = 20, 8
		var data [][]byte
		for i := range blocks {
			data = append(data, bytes.Repeat([]byte{byte(i + 1)}, blockSize))
		}
		data[blocks-1] = data[blocks-1][:blockSize-1]
		fi := testFile(data...)
		fi.Name = name
		dir := t.TempDir()
		stage, err := os.OpenRoot(dir)
		if err != nil {
			t.Fatal(err)
		}
		defer stage.Close()
		var p *partialFile
		durable := map[int]bool{}
		// reopen is a new process after a kill; reread bounds the bytes it reads back, -1 for any.
		reopen := func(reread int) {
			t.Helper()
			if p != nil {
				p.file.Close()
			}
			part, bitmap := stagingNames("media", name)
			file, err := stage.OpenFile(part, os.O_CREATE|os.O_RDWR, 0o600)
			if err != nil {
				t.Fatal(err)
			}
			p = &partialFile{root: stage, folder: "media", file: file, part: part, bitmap: bitmap}
			reader := &countingReader{ReaderAt: file}
			if err := p.load(context.Background(), fi, reader); err != nil {
				t.Fatal(err)
			}
			if reread >= 0 && reader.bytes > reread {
				t.Fatalf("resume read %d bytes from the part, want at most %d", reader.bytes, reread)
			}
			for i := range blocks {
				got := make([]byte, len(data[i]))
				if n, err := file.ReadAt(got, fi.Blocks[i].Offset); err != nil && err != io.EOF {
					t.Fatal(err)
				} else if intact := bytes.Equal(got[:n], data[i]); p.verified(i) && !intact {
					t.Fatalf("block %d is verified with other bytes on disk", i)
				} else if durable[i] && intact && !p.verified(i) {
					t.Fatalf("checkpointed block %d was lost", i)
				}
				durable[i] = p.verified(i)
			}
		}
		reopen(-1)
		defer func() { p.file.Close() }()
		// Damage from outside; a new modification time always shows it.
		damaged := func(err error) {
			t.Helper()
			if err != nil {
				t.Fatal(err)
			}
			later := time.Now().Add(time.Hour)
			if err := stage.Chtimes(p.part, later, later); err != nil {
				t.Fatal(err)
			}
			reopen(-1)
		}
		for len(ops) >= 2 {
			op, arg := ops[0]%6, int(ops[1])
			ops = ops[2:]
			switch op {
			case 0, 1: // A batch: whole with its checkpoint, or killed after some whole blocks and a torn one.
				var batch []int
				for i := arg % blocks; i < blocks && len(batch) < 1+arg%flushBatch; i++ {
					if !p.verified(i) {
						batch = append(batch, i)
					}
				}
				if len(batch) == 0 {
					continue
				}
				if err := p.beginBatch(batch); err != nil {
					t.Fatal(err)
				}
				written := len(batch)
				if op == 1 {
					written = arg / 32 % len(batch)
				}
				size := 0
				for n, i := range batch {
					size += len(data[i])
					piece := data[i]
					if n == written {
						piece = piece[:arg%len(piece)]
					} else if n > written {
						continue
					}
					if _, err := p.file.WriteAt(piece, fi.Blocks[i].Offset); err != nil {
						t.Fatal(err)
					}
				}
				if op == 1 {
					reopen(size)
					continue
				}
				for _, i := range batch {
					p.mark(i)
					durable[i] = true
				}
				if err := p.checkpoint(); err != nil {
					t.Fatal(err)
				}
			case 2:
				reopen(0)
			case 3: // Other bytes in the part.
				_, err := p.file.WriteAt([]byte{byte(arg), 0xff}, int64(arg)%fi.Size)
				damaged(err)
			case 4: // A shorter part.
				damaged(p.file.Truncate(int64(arg) % fi.Size))
			case 5: // A damaged, cut or missing bitmap.
				raw, err := stage.ReadFile(p.bitmap)
				if err != nil {
					t.Fatal(err)
				}
				at := arg * len(raw) / 256
				if arg%3 == 0 {
					err = stage.Remove(p.bitmap)
				} else if arg%3 == 1 {
					err = stage.WriteFile(p.bitmap, raw[:at], 0o600)
				} else {
					raw[at] ^= byte(1 + arg/32)
					err = stage.WriteFile(p.bitmap, raw, 0o600)
				}
				damaged(err)
			}
		}
		reopen(0)
	})
}

// announceMessage is Syncthing's discoproto.Announce, which it does not export.
var announceMessage = func() protoreflect.MessageDescriptor {
	field := func(name string, number int32, label descriptorpb.FieldDescriptorProto_Label, typ descriptorpb.FieldDescriptorProto_Type) *descriptorpb.FieldDescriptorProto {
		return &descriptorpb.FieldDescriptorProto{Name: &name, Number: &number, Label: &label, Type: &typ}
	}
	optional, repeated := descriptorpb.FieldDescriptorProto_LABEL_OPTIONAL, descriptorpb.FieldDescriptorProto_LABEL_REPEATED
	file, err := protodesc.NewFile(&descriptorpb.FileDescriptorProto{
		Name: proto.String("announce.proto"), Syntax: proto.String("proto3"),
		MessageType: []*descriptorpb.DescriptorProto{{Name: proto.String("Announce"), Field: []*descriptorpb.FieldDescriptorProto{
			field("id", 1, optional, descriptorpb.FieldDescriptorProto_TYPE_BYTES),
			field("addresses", 2, repeated, descriptorpb.FieldDescriptorProto_TYPE_STRING),
			field("instance_id", 3, optional, descriptorpb.FieldDescriptorProto_TYPE_INT64),
		}}},
	}, nil)
	if err != nil {
		panic(fmt.Sprint("announce descriptor: ", err))
	}
	return file.Messages().Get(0)
}()

// Any host on the local network can send a packet to the probe, which reads it
// on a goroutine without a recover. It must read the same device as protobuf.
func FuzzAnnouncedID(f *testing.F) {
	f.Add(probeAnnouncement()[4:])
	f.Add(localAnnouncement(protocol.DeviceID{1, 2, 3}, []string{"tcp://192.0.2.1:22000"})[4:])
	f.Add([]byte{0x0a, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0x7f})
	f.Fuzz(func(t *testing.T, body []byte) {
		announcedID(body)
		got, ok := announcedID(append(binary.BigEndian.AppendUint32(nil, discover.Magic), body...))
		message := dynamicpb.NewMessage(announceMessage)
		if proto.Unmarshal(body, message) != nil {
			return
		}
		ids := 0
		for b := body; len(b) > 0; {
			num, typ, n := protowire.ConsumeField(b)
			if num == 1 && typ == protowire.BytesType {
				ids++
			}
			b = b[n:]
		}
		// protobuf takes the last of repeated values, the probe the first; no sender repeats it.
		if ids > 1 {
			return
		}
		want, err := protocol.DeviceIDFromBytes(message.Get(announceMessage.Fields().ByNumber(1)).Bytes())
		if ok != (err == nil) || ok && got != want {
			t.Errorf("read %v %v, protobuf %v %v", got, ok, want, err)
		}
	})
}
