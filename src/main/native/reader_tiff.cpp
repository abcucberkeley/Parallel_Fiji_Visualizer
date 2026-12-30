// TIFF half of libParallelReadC: JNI bindings for edu.abc.berkeley.ParallelReadNative.
// Delegates to cpp-tiff; this translation unit must only see cpp-tiff headers
// (see CMakeLists.txt -- helperfunctions.h clashes between the upstreams).
//
// getTiffInfo describes a file from one open and one walk of its directories
// (cpp-tiff's TiffInfo, as a long[] for Java). Every read takes that
// description back; one that also says where each directory starts
// (getTiffInfoAndPlaces) spares a read of a few slices of a deep stack the
// walk to them, but holds only while the file stays as it was: TiffImage.java
// looks at its times, and the read at its links (placesHold). A read returns ImageJ planes for the file's slices
// [zStart, zEnd): one per slice, or for images with several samples per pixel
// one per sample, a slice's samples one after another (as ImageJ orders
// channels). 8-bit color is instead packed into ImageJ RGB pixels by RGB8.
//
// ImageJ stacks (TiffInfo.imageJ: one directory followed by every slice,
// uncompressed, which is how ImageJ saves stacks over 4 GB) are read here, not
// by cpp-tiff, whose reader for them is one stream on one thread: every thread
// reads its own stretch of the slices through its own handle (raw_file.h),
// straight into Java's planes when they take the samples as stored
// (readIntoPlanes), otherwise through one reused buffer of whole slices that
// the conversions below empty into the planes. A file whose first directory
// this code cannot follow is read by cpp-tiff as before.
//
// With the environment variable PFV_TIMING set, every read prints one line
// on stderr with the seconds of its parts.

#include <jni.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <new>
#include <string>
#include <vector>

#include "parallelreadtiff.h"
#include "helperfunctions.h" // cpp-tiff's

#ifdef __linux__
#include <sys/mman.h>
#include <unistd.h>
#endif

#include "jni_marshal.h"
#include "stop_flag.h"
#include "raw_file.h"
#include "freed_aside.h"
#include "edu_abc_berkeley_ParallelReadNative.h"

namespace {

// TiffInfo's fields in the order of Java's long[] (ParallelReadNative.TIFF_*)
enum { I_WIDTH, I_HEIGHT, I_SLICES, I_DIRECTORIES, I_BITS, I_SAMPLES, I_SAMPLE_FORMAT, I_STRIP_SIZE,
	I_COMPRESSION, I_PLANAR, I_TILED, I_IMAGEJ, I_IMAGEJ_IMAGES, I_DATA_OFFSET, I_COUNT };

const char* const readFailed = "Parallel TIFF read failed (is the file damaged?)";

// The most bytes of slices a read of an ImageJ stack converts through one
// native buffer, at least one slice
const uint64_t imageJSlabBytes = (uint64_t)1 << 30;
// cpp-tiff reads in slabs of at least this many bytes, in at most
// maxTiffSlabs of them, and in at most one per sliceBytesPerSlab of a slice
// (but 2 if that makes fewer; see tiffSlabSlices)
const uint64_t leastTiffSlabBytes = (uint64_t)4 << 30;
const uint64_t maxTiffSlabs = 8;
const uint64_t sliceBytesPerSlab = (uint64_t)1 << 20;
// For tests (setTiffSlabBytes): both of the slab sizes above, when not 0
uint64_t slabOverride = 0;

bool timing() {
	static const bool on = getenv("PFV_TIMING") != nullptr;
	return on;
}

double now() {
	return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

// The most directories libtiff follows (its TIFF_MAX_DIR_COUNT)
const jlong mostDirectories = 1048576;

// places: where the directories of the file described start, if a says so. The
// image may have been opened with more or fewer: info.offsets has one for each
// of its own, 0 (which cpp-tiff walks to) where the file has none.
bool infoFromJava(JNIEnv* env, jlongArray a, TiffInfo& info, std::vector<uint64_t>& places) {
	const jsize length = a == nullptr ? 0 : env->GetArrayLength(a);
	jlong v[I_COUNT];
	if (length >= I_COUNT) env->GetLongArrayRegion(a, 0, I_COUNT, v);
	if (length < I_COUNT || (length > I_COUNT && (v[I_DIRECTORIES] < 0 || v[I_DIRECTORIES] > mostDirectories))) {
		pfv::throwRuntime(env, "Invalid TIFF description: get it from getTiffInfo");
		return false;
	}
	info.x = (uint64_t)v[I_WIDTH];
	info.y = (uint64_t)v[I_HEIGHT];
	info.z = (uint64_t)v[I_SLICES];
	info.directories = (uint64_t)v[I_DIRECTORIES];
	info.bits = (uint64_t)v[I_BITS];
	info.samples = (uint64_t)v[I_SAMPLES];
	info.sampleFormat = (uint16_t)v[I_SAMPLE_FORMAT];
	info.stripSize = (uint64_t)v[I_STRIP_SIZE];
	info.compression = (uint16_t)v[I_COMPRESSION];
	info.planar = v[I_PLANAR] != 0;
	info.tiled = v[I_TILED] != 0;
	info.imageJ = v[I_IMAGEJ] != 0;
	info.imageJImages = (uint64_t)v[I_IMAGEJ_IMAGES];
	if (length > I_COUNT) {
		places.resize((size_t)(length - I_COUNT));
		env->GetLongArrayRegion(a, I_COUNT, length - I_COUNT, reinterpret_cast<jlong*>(places.data()));
		info.offsets = places;
		info.offsets.resize((size_t)info.directories);
	}
	return true;
}

// Threads for reading slices [zStart, zEnd): about one per MiB. Every core on
// a small file is slower than a few (300 2048x2048 16-bit files: 1.08 s with
// 48 threads, 0.32 s with 6), as each thread opens the file.
uint64_t threadsFor(const TiffInfo& info, jlong zStart, jlong zEnd) {
	const uint64_t slices = zEnd > zStart ? (uint64_t)(zEnd - zStart) : 1;
	const uint64_t bytes = slices * info.x * info.y * info.samples * (info.bits / 8);
	return (bytes + (1u << 20) - 1) >> 20;
}

// Frees buf (from malloc, bytes long). The kernel hands back a big buffer's
// pages on the thread that frees it, at 20-40 GB/s (0.2-0.4 s for 8.4 GB,
// 2.3-3.5 s for 67 GB); on Linux every thread first hands back a part of them
// (MADV_DONTNEED, which threads do side by side), and free then only unmaps
// the addresses: 0.05-0.07 s for 8.4 GB, 0.5-0.6 s for 67 GB on 48 cores.
// Elsewhere free does it all, on Windows on a thread of its own (releaseAfter).
void release(void* buf, uint64_t bytes) {
#ifdef __linux__
	const uint64_t piece = (uint64_t)64 << 20;
	const long page = sysconf(_SC_PAGESIZE);
	if (buf != nullptr && bytes >= 2 * piece && page > 0) {
		const uint64_t a = ((uint64_t)(uintptr_t)buf + page - 1) / page * page, e = ((uint64_t)(uintptr_t)buf + bytes) / page * page;
		const int64_t pieces = (int64_t)((e - a + piece - 1) / piece);
		#pragma omp parallel for schedule(static)
		for (int64_t k = 0; k < pieces; k++) {
			const uint64_t p = a + (uint64_t)k * piece;
			madvise((void*)(uintptr_t)p, (size_t)(p + piece < e ? piece : e - p), MADV_DONTNEED);
		}
	}
#else
	(void)bytes;
#endif
	free(buf);
}

// The same at the end of a read, which on Windows does not wait for it
void releaseAfter(JNIEnv* env, void* buf, uint64_t bytes) {
#ifdef _WIN32
	if (pfv::freeAside(env, buf)) return;
#else
	(void)env;
#endif
	release(buf, bytes);
}

// A read: the file, its description, and its slices [zStart, zStart + slices)
struct Request {
	std::string path; // as the libraries open it (see pfv::nativePath)
	TiffInfo info;
	std::vector<uint64_t> places; // of the file's directories, if they are not to be walked to
	uint64_t zStart = 0, slices = 0;
	pfv::StopFlag stop;

	uint64_t sliceBytes() const { return info.x * info.y * info.samples * (info.bits / 8); }
	// Java planes: one per slice, or per sample of each slice
	uint64_t planes() const { return slices * info.samples; }
};

// The read of slices [zStart, zEnd), checked to lie in the file and to have
// samples elemBytes wide. On failure a Java exception is pending.
bool request(JNIEnv* env, jstring fileName, jlongArray jInfo, jlong zStart, jlong zEnd, uint64_t elemBytes, Request& r) {
	if (!infoFromJava(env, jInfo, r.info, r.places)) return false;
	if (zStart < 0 || zEnd <= zStart || (uint64_t)zEnd > r.info.z) {
		pfv::throwRuntime(env, "The slices to read lie outside the TIFF");
		return false;
	}
	if (r.info.bits != elemBytes * 8) {
		pfv::throwRuntime(env, "The TIFF's data type does not match the read");
		return false;
	}
	pfv::NativePath path;
	if (!pfv::nativePath(env, fileName, path)) return false;
	r.path = path.native;
	r.zStart = (uint64_t)zStart;
	r.slices = (uint64_t)(zEnd - zStart);
	r.stop = pfv::StopFlag(env);
	return true;
}

// dest if it holds the read's planes (planes of the image's x*y pixels), or
// new planes if it is null; on failure null with a Java exception pending
template <typename D>
jobjectArray planesFor(JNIEnv* env, const Request& r, uint64_t planes, jobjectArray dest) {
	if (dest == nullptr) // allocated (and left zero) a batch at a time
		return pfv::slicesToJavaWith<D>(env, r.info.x * r.info.y, planes, nullptr, [](D* const*, uint64_t, uint64_t) {});
	if ((uint64_t)env->GetArrayLength(dest) == planes) return dest;
	pfv::throwRuntime(env, "Destination planes do not match the image slice count");
	return nullptr;
}

// ---- ImageJ stacks ----

// Where an ImageJ stack's slices lie: one after another from the first
// strip's offset, in the file's byte order. Not found, the offset is 0, the
// earliest the slices of a stack cpp-tiff reads can start (see holdsRead).
struct ImageJStack {
	bool found = false;
	uint64_t offset = 0;
	bool swap = false; // the file's byte order is not this machine's
	int64_t fileBytes = -1;
};

uint64_t fromBytes(const uint8_t* p, unsigned n, bool bigEndian) {
	uint64_t v = 0;
	for (unsigned i = 0; i < n; i++) v = bigEndian ? (v << 8) | p[i] : v | (uint64_t)p[i] << (8 * i);
	return v;
}

bool hostBigEndian() {
	const uint16_t one = 1;
	uint8_t first;
	memcpy(&first, &one, 1);
	return first == 0;
}

// Whether a directory (of a file of size bytes) starts at at, and links to the
// one at next (0: is the last). Its entries are only counted, and must lie in
// the file with the link: anything may be there.
bool linksTo(pfv::RawFile& f, uint64_t size, bool big, bool be, uint64_t at, uint64_t next) {
	const unsigned countBytes = big ? 8 : 2, entryBytes = big ? 20 : 12, linkBytes = big ? 8 : 4;
	uint8_t b[8];
	if (at == 0 || at > size || size - at < countBytes || !f.readAt(b, countBytes, at)) return false;
	const uint64_t entries = fromBytes(b, countBytes, be);
	if (entries == 0 || entries > 65535) return false; // (more libtiff does not take)
	const uint64_t link = countBytes + entries * entryBytes;
	return size - at >= link + linkBytes && f.readAt(b, linkBytes, at + link) && fromBytes(b, linkBytes, be) == next;
}

// Whether the directories of the file's slices [z0, z1) are still at places,
// where they were when it was described, as far as their links tell: those of
// the slices and of the one before them; and so that a file whose directories
// all moved by a whole number of them shows (saved again with a slice less,
// say), the header's, the first directory's and the last one's. What cannot
// show is another order, or number, of directories between the second and the
// one before z0, or between z1 and the last, that leaves all these in place.
bool placesHold(const std::string& path, const std::vector<uint64_t>& places, uint64_t z0, uint64_t z1) {
	pfv::RawFile f(path.c_str());
	const int64_t length = f.isOpen() ? f.size() : -1;
	uint8_t h[8];
	if (length < 8 || !f.readAt(h, 8, 0) || h[0] != h[1] || (h[0] != 'I' && h[0] != 'M')) return false;
	const uint64_t size = (uint64_t)length, n = places.size();
	const bool be = h[0] == 'M', big = fromBytes(h + 2, 2, be) == 43;
	if (!big && fromBytes(h + 2, 2, be) != 42) return false;
	if (big && (fromBytes(h + 4, 2, be) != 8 || !f.readAt(h, 8, 8))) return false;
	if (z1 > n || n == 0 || (big ? fromBytes(h, 8, be) : fromBytes(h + 4, 4, be)) != places[0]) return false;
	const auto holds = [&](uint64_t d) { return linksTo(f, size, big, be, places[d], d + 1 < n ? places[d + 1] : 0); };
	if (!holds(0) || !holds(n - 1)) return false;
	for (uint64_t d = z0 > 0 ? z0 - 1 : 0; d < z1; d++)
		if (!holds(d)) return false;
	return true;
}

// The first strip's offset and the byte order, from the first directory of a
// classic TIFF or a BigTIFF (StripOffsets as SHORT, LONG or LONG8, inline or
// at an offset; with anyType also as the other integer types libtiff takes,
// BYTE, SBYTE, SSHORT, SLONG and SLONG8, a signed one when not negative: such
// files are read by cpp-tiff, from the same offset). False if the directory
// is not as expected.
bool readFirstDirectory(pfv::RawFile& f, ImageJStack& s, bool anyType = false) {
	uint8_t h[16];
	if (!f.readAt(h, 8, 0) || h[0] != h[1] || (h[0] != 'I' && h[0] != 'M')) return false;
	const bool be = h[0] == 'M';
	const uint64_t version = fromBytes(h + 2, 2, be);
	const bool big = version == 43;
	uint64_t ifd;
	if (version == 42) ifd = fromBytes(h + 4, 4, be);
	else if (big && fromBytes(h + 4, 2, be) == 8 && f.readAt(h + 8, 8, 8)) ifd = fromBytes(h + 8, 8, be);
	else return false;
	// A directory: the number of entries, then each entry's tag, type, count
	// and value, or the value's offset when it does not fit
	const unsigned countBytes = big ? 8 : 2, entryBytes = big ? 20 : 12, valueBytes = big ? 8 : 4;
	uint8_t c[8];
	if (!f.readAt(c, countBytes, ifd)) return false;
	const uint64_t entries = fromBytes(c, countBytes, be);
	if (entries == 0 || entries > 65535) return false;
	std::vector<uint8_t> e((size_t)(entries * entryBytes));
	if (!f.readAt(e.data(), e.size(), ifd + countBytes)) return false;
	for (uint64_t i = 0; i < entries; i++) {
		const uint8_t* q = e.data() + i * entryBytes;
		if (fromBytes(q, 2, be) != 273) continue; // StripOffsets
		const uint64_t type = fromBytes(q + 2, 2, be), count = fromBytes(q + 4, valueBytes, be);
		unsigned size = type == 3 ? 2 : type == 4 ? 4 : type == 16 ? 8 : 0;
		const bool isSigned = type == 6 || type == 8 || type == 9 || type == 17;
		if (anyType && size == 0) size = type == 1 || type == 6 ? 1 : type == 8 ? 2 : type == 9 ? 4 : type == 17 ? 8 : 0;
		if (size == 0 || count == 0) return false;
		const uint8_t* value = q + 4 + valueBytes;
		uint8_t first[8];
		if (count > valueBytes / size) {
			if (!f.readAt(first, size, fromBytes(value, valueBytes, be))) return false;
			value = first;
		}
		s.offset = fromBytes(value, size, be);
		if (isSigned && (s.offset >> (8 * size - 1)) != 0) return false; // negative
		s.swap = be != hostBigEndian();
		return true;
	}
	return false;
}

// The layout of r's file if it is an ImageJ stack this code can read; found
// is false for every other file, which cpp-tiff reads. The size of an ImageJ
// stack's file is found either way.
ImageJStack imageJStack(const Request& r) {
	ImageJStack s;
	if (!r.info.imageJ) return s;
	pfv::RawFile f(r.path.c_str());
	if (!f.isOpen()) return s;
	s.fileBytes = f.size();
	s.found = readFirstDirectory(f, s);
	return s;
}

// Where an ImageJ stack's slices start (its first strip's offset, from which
// the reads take them), for Java to count the slices the file holds whole;
// -1 when its first directory cannot be followed. An offset of 2^63 or more,
// past the end of any file, arrives as 2^63 - 1. Asked only of stacks of
// several slices (images=): a single plane has no slices to drop, and every
// ImageJ-saved 2D TIFF would cost another open of its file.
jlong imageJDataOffset(const std::string& path) {
	pfv::RawFile f(path.c_str());
	ImageJStack s;
	if (!f.isOpen() || !readFirstDirectory(f, s, true)) return -1;
	return s.offset > (uint64_t)INT64_MAX ? (jlong)INT64_MAX : (jlong)s.offset;
}

// Whether the file holds every byte of the read: a file cut short fails
// before anything is read (a read that comes up short fails as well). The
// end is found without the sum overflowing: with a crafted strip offset near
// 2^64 it wrapped to a place inside the file.
bool holdsRead(JNIEnv* env, const Request& r, const ImageJStack& s) {
	if (s.fileBytes < 0) return true;
	const uint64_t file = (uint64_t)s.fileBytes, slice = r.sliceBytes(), end = r.zStart + r.slices;
	if (s.offset <= file && (slice == 0 || end <= (file - s.offset) / slice)) return true;
	pfv::throwRuntime(env, readFailed);
	return false;
}

// The handles of a read, one per thread of its parallel regions, each opened
// by its thread when first used and closed at the end of the read
class Handles {
	const std::string& path;
	std::vector<std::unique_ptr<pfv::RawFile>> files;
public:
	explicit Handles(const std::string& path) : path(path), files((size_t)omp_get_max_threads()) {}

	// The calling thread's handle, or null if it cannot be opened
	pfv::RawFile* mine() {
		std::unique_ptr<pfv::RawFile>& f = files[(size_t)omp_get_thread_num()];
		if (!f) f.reset(new (std::nothrow) pfv::RawFile(path.c_str()));
		return f && f->isOpen() ? f.get() : nullptr;
	}
};

// Reverses the bytes of each sample (elemBytes wide) of bytes bytes at p
void swapSamples(void* p, uint64_t bytes, unsigned elemBytes) {
	if (elemBytes == 2) {
		uint16_t* s = (uint16_t*)p;
		for (uint64_t i = 0, n = bytes / 2; i < n; i++) s[i] = __builtin_bswap16(s[i]);
	}
	else if (elemBytes == 4) {
		uint32_t* s = (uint32_t*)p;
		for (uint64_t i = 0, n = bytes / 4; i < n; i++) s[i] = __builtin_bswap32(s[i]);
	}
	else if (elemBytes == 8) {
		uint64_t* s = (uint64_t*)p;
		for (uint64_t i = 0, n = bytes / 8; i < n; i++) s[i] = __builtin_bswap64(s[i]);
	}
}

// Pieces of the file a thread reads at a time: small enough that its bytes
// are swapped while they are still in the cache (4 MiB pieces made the read
// of the 40 GB stack 10-25% slower)
const uint64_t pieceBytes = (uint64_t)1 << 20;

// Reads the bytes bytes of the file at at into buf with every thread, each
// through its own handle a contiguous run of pieces in file order (a
// sequential stream, which the kernel reads ahead), the bytes of each piece
// swapped (samples elemBytes wide) right after it is read. False if a read
// fails, the file ends first, or stop was raised.
bool readRange(Handles& files, uint64_t at, void* buf, uint64_t bytes, unsigned elemBytes, bool swap, const pfv::StopFlag& stop) {
	const int64_t pieces = (int64_t)((bytes + pieceBytes - 1) / pieceBytes);
	std::atomic<bool> failed(false);
	#pragma omp parallel for schedule(static)
	for (int64_t k = 0; k < pieces; k++) {
		if (failed.load(std::memory_order_relaxed)) continue;
		const uint64_t a = (uint64_t)k * pieceBytes, n = a + pieceBytes < bytes ? pieceBytes : bytes - a;
		char* d = (char*)buf + a;
		pfv::RawFile* f = stop.isRaised() ? nullptr : files.mine();
		if (f == nullptr || !f->readAt(d, n, at + a)) failed = true;
		else if (swap) swapSamples(d, n, elemBytes);
	}
	return !failed;
}

// A read straight into Java's planes pins them a batch at a time, and keeps
// the JVM's collector out until the batch is done. So batches are sized to
// take about batchSeconds at the rate of the batch before (the first is
// small, and none more than 8 times the one before): other threads that need
// a collection meanwhile wait no longer than that, even on slow storage,
// while a fast read is not cut into many batches, each of which waits for its
// slowest thread (at 256 MB a batch, the 40 GB stack read from the page cache
// took 1.0-2.3 s on Java 8 instead of 0.8-0.9 s in one batch).
const double batchSeconds = 0.1;
const uint64_t firstBatchBytes = (uint64_t)64 << 20;
// Lanes start on multiples of this, and a lane's batch reads a multiple of it
// unless it ends at a plane's end or the lane's (every piece holds whole
// samples)
const uint64_t laneAlign = 4096;

// Slices of r's ImageJ stack into Java's planes as they are stored (T as on
// disk, one sample per pixel): read straight into the pinned planes. The
// read's bytes are cut into lanes, one per thread, and every batch continues
// each lane where the batch before stopped, so that each thread's handle
// reads one sequential stream from the start of the read to its end, which
// the kernel reads ahead. (With each batch cut afresh into runs, every thread
// moved on to a new place in the file at each batch and its read-ahead started
// over: the 40 GB stack read cold in 16-18 s instead of 10-12 s, the storage's
// own rate on that day.) The lanes jump over planes that are left out, whose
// bytes do not count in the next batch's size.
template <typename T>
jobjectArray readIntoPlanes(JNIEnv* env, const Request& r, const ImageJStack& s, jobjectArray dest) {
	if (!holdsRead(env, r, s)) return nullptr;
	jobjectArray out = planesFor<T>(env, r, r.slices, dest);
	if (out == nullptr) return nullptr;
	const double t0 = now();
	const uint64_t n = r.info.x * r.info.y, planeBytes = n * sizeof(T), bytes = r.slices * planeBytes;
	const uint64_t at = s.offset + r.zStart * planeBytes; // where the read starts in the file
	// Lane l is the read's bytes [cur[l], end[l]); a batch reads [cur[l], stop[l])
	const uint64_t lanes = (uint64_t)omp_get_max_threads();
	std::vector<uint64_t> cur(lanes), stop(lanes), end(lanes), first(lanes);
	for (uint64_t l = 0; l < lanes; l++) cur[l] = bytes / lanes * l / laneAlign * laneAlign;
	for (uint64_t l = 0; l < lanes; l++) end[l] = l + 1 < lanes ? cur[l + 1] : bytes;
	// The most planes a lane's batch touches, so that a batch pins no more
	// than maxBatchPlanes
	const uint64_t lanePlanes = pfv::maxBatchPlanes / lanes > 1 ? pfv::maxBatchPlanes / lanes : 1;
	uint64_t perLane = firstBatchBytes / lanes; // the next batch's bytes of each lane
	Handles files(r.path);
	std::atomic<bool> failed(false);
	std::vector<uint64_t> idx; // the batch's planes, in file order
	uint64_t batches = 0, largest = 0, allSkipped = 0;
	for (;;) {
		perLane = perLane < laneAlign ? laneAlign : perLane / laneAlign * laneAlign;
		idx.clear();
		uint64_t batchBytes = 0;
		for (uint64_t l = 0; l < lanes; l++) {
			const uint64_t planeCap = (cur[l] / planeBytes + lanePlanes) * planeBytes;
			stop[l] = cur[l] + perLane < end[l] ? cur[l] + perLane : end[l];
			if (stop[l] > planeCap) stop[l] = planeCap;
			if (stop[l] <= cur[l]) continue;
			batchBytes += stop[l] - cur[l];
			for (uint64_t p = cur[l] / planeBytes; p <= (stop[l] - 1) / planeBytes; p++)
				if (idx.empty() || idx.back() != p) idx.push_back(p);
		}
		if (idx.empty()) break;
		for (uint64_t l = 0; l < lanes; l++)
			if (stop[l] > cur[l]) first[l] = (uint64_t)(std::lower_bound(idx.begin(), idx.end(), cur[l] / planeBytes) - idx.begin());
		double t = 0;
		std::atomic<uint64_t> skipped(0);
		const bool pinned = pfv::fillJavaPlanes<T>(env, out, n, idx.data(), idx.size(), r.stop, [&](T* const* dst, uint64_t, uint64_t) {
			const double a = now();
			// Thread l reads lane l in every batch (and so through the same handle)
			#pragma omp parallel for schedule(static, 1)
			for (int64_t l = 0; l < (int64_t)lanes; l++) {
				uint64_t k = first[l];
				for (uint64_t pos = cur[l]; pos < stop[l] && !failed.load(std::memory_order_relaxed);) {
					const uint64_t in = pos % planeBytes;
					while (idx[k] < pos / planeBytes) k++;
					if (dst[k] == nullptr) {
						const uint64_t to = std::min(stop[l], pos - in + planeBytes);
						skipped += to - pos;
						pos = to;
						continue;
					}
					uint64_t m = planeBytes - in < pieceBytes ? planeBytes - in : pieceBytes;
					if (m > stop[l] - pos) m = stop[l] - pos;
					char* d = (char*)dst[k] + in;
					pfv::RawFile* f = r.stop.isRaised() ? nullptr : files.mine();
					if (f == nullptr || !f->readAt(d, m, at + pos)) failed = true;
					else if (s.swap) swapSamples(d, m, sizeof(T));
					pos += m;
				}
			}
			t = now() - a;
		}, [&](uint64_t) { return (uint64_t)idx.size(); });
		if (!pinned) return nullptr;
		if (failed) break;
		cur = stop;
		batches++;
		batchBytes -= skipped;
		allSkipped += skipped;
		if (batchBytes == 0) continue; // (nothing to tell the rate by)
		if (batchBytes > largest) largest = batchBytes;
		const double next = t > 0 ? batchBytes / lanes * batchSeconds / t : 8.0 * perLane;
		perLane = next < 8.0 * perLane ? (uint64_t)next : 8 * perLane;
	}
	if (timing())
		fprintf(stderr, "    [native tiff] ImageJ stack read into Java planes %.3f s (%.2f GB, %.2f GB of it left out, %llu batches of up to %.2f GB, threads %d)\n",
			now() - t0, bytes / 1e9, allSkipped / 1e9, (unsigned long long)batches, largest / 1e9, omp_get_max_threads());
	if (failed) {
		if (!r.stop.ends(env)) pfv::throwRuntime(env, readFailed);
		return nullptr;
	}
	return out;
}

// Slices of r's ImageJ stack read a slab at a time through one reused buffer
// of whole slices (at most imageJSlabBytes, at least one slice); after each
// slab, deliver(buf, s0, s1) moves the read's slices [s0, s1) from buf into
// Java's planes. False, with a Java exception pending, if a read or a delivery fails.
template <typename Deliver>
bool readImageJSlabs(JNIEnv* env, const Request& r, const ImageJStack& s, Deliver deliver) {
	if (!holdsRead(env, r, s)) return false;
	const uint64_t sliceBytes = r.sliceBytes();
	uint64_t per = (slabOverride > 0 ? slabOverride : imageJSlabBytes) / sliceBytes;
	if (per < 1) per = 1;
	if (per > r.slices) per = r.slices;
#ifdef _WIN32
	pfv::roomForBuffer(per * sliceBytes);
#endif
	void* buf = malloc((size_t)(per * sliceBytes));
	if (buf == nullptr) {
		pfv::throwRuntime(env, "Not enough native memory to read the TIFF");
		return false;
	}
	Handles files(r.path);
	bool ok = true;
	double tRead = 0, tDeliver = 0;
	for (uint64_t s0 = 0; s0 < r.slices && ok; s0 += per) {
		const uint64_t s1 = s0 + per < r.slices ? s0 + per : r.slices;
		const double a = now();
		ok = readRange(files, s.offset + (r.zStart + s0) * sliceBytes, buf, (s1 - s0) * sliceBytes, (unsigned)(r.info.bits / 8), s.swap, r.stop);
		const double b = now();
		if (ok) ok = deliver(buf, s0, s1);
		else if (!r.stop.ends(env)) pfv::throwRuntime(env, readFailed);
		tRead += b - a;
		tDeliver += now() - b;
	}
	const double t1 = now();
	releaseAfter(env, buf, per * sliceBytes);
	if (timing())
		fprintf(stderr, "    [native tiff] ImageJ stack read through a %.2f GB buffer: reads %.3f s, into Java planes %.3f s, free %.3f s (%.2f GB, threads %d)\n",
			per * sliceBytes / 1e9, tRead, tDeliver, now() - t1, r.slices * sliceBytes / 1e9, omp_get_max_threads());
	return ok;
}

// ---- Every read ----

// Moves the read's slices [s0, s1), stored in buf as in the file ((z, y, x[,
// sample]) row-major), into their Java planes of dest as D, one plane per
// slice, or one per sample of each slice (plane s + samples*z), each element
// converted by conv on its way. The samples are split straight into Java's
// arrays, with no intermediate copy. False with a Java exception pending if
// a plane is missing or the wrong size, or the read was stopped.
template <typename S, typename D, typename Conv>
bool slabToJava(JNIEnv* env, const Request& r, const void* buf, uint64_t s0, uint64_t s1, jobjectArray dest, Conv conv) {
	const TiffInfo& info = r.info;
	const uint64_t samples = info.samples, n = info.x * info.y, planes = (s1 - s0) * samples;
	std::vector<uint64_t> idx(planes), base(planes);
	for (uint64_t p = 0; p < planes; p++) {
		idx[p] = s0 * samples + p;
		base[p] = (p / samples) * n * samples + p % samples;
	}
	const pfv::PlaneLayout layout = { info.x, info.y, samples, info.x * samples, base.data() };
	const S* src = (const S*)buf;
	return pfv::fillJavaPlanes<D>(env, dest, n, idx.data(), planes, r.stop,
		[&](D* const* dst, uint64_t k0, uint64_t count) { pfv::fillPlanes<S, D>(dst, k0, count, src, layout, conv); });
}

// The same for 8-bit color: the read's slices [s0, s1) packed into ImageJ RGB
// pixels (0xff000000 | r<<16 | g<<8 | b; alpha, if present, dropped), one
// plane per slice, straight into Java's arrays
bool rgbSlabToJava(JNIEnv* env, const Request& r, const void* buf, uint64_t s0, uint64_t s1, jobjectArray dest) {
	const uint64_t slices = s1 - s0, n = r.info.x * r.info.y, samples = r.info.samples;
	std::vector<uint64_t> idx(slices);
	for (uint64_t k = 0; k < slices; k++) idx[k] = s0 + k;
	const uint8_t* src = (const uint8_t*)buf;
	return pfv::fillJavaPlanes<int32_t>(env, dest, n, idx.data(), slices, r.stop, [&](int32_t* const* dst, uint64_t first, uint64_t planes) {
		std::vector<uint64_t> there; // the planes not left out
		for (uint64_t p = 0; p < planes; p++)
			if (dst[p] != nullptr) there.push_back(p);
		const uint64_t count = there.size();
		const uint64_t block = 1u << 16, per = (n + block - 1) / block;
		const int64_t total = (int64_t)(count * per);
		#pragma omp parallel for schedule(static) if(count * n * 4 > (1u << 20))
		for (int64_t k = 0; k < total; k++) {
			const uint64_t p = there[(uint64_t)k / per], i0 = ((uint64_t)k % per) * block, i1 = i0 + block < n ? i0 + block : n;
			const uint8_t* s = src + (first + p) * n * samples;
			int32_t* d = dst[p];
			for (uint64_t i = i0; i < i1; i++) {
				const uint8_t* q = s + i * samples;
				d[i] = (int32_t)(0xFF000000u | ((uint32_t)q[0] << 16) | ((uint32_t)q[1] << 8) | (uint32_t)q[2]);
			}
		}
	});
}

// Slices of a cpp-tiff read per slab, or all of them for a read in one piece.
// A buffer of the whole image holds the image twice beside Java's planes (a
// 67 GB TIFF peaked at 197 GB) and has every page zeroed by the kernel; one
// buffer reused slab after slab touches its pages once. But every cpp-tiff
// call makes each of its threads open the file and walk the directories to
// the slab's first slice, about 17 us per directory on 48 cores (10,000
// slices of 1.8 MB read in 0.9-1.0 s in one piece, 1.1 s in 2 slabs, 1.4 s
// in 4, 2.1 s in 8), against a decode of about 20 GB/s; so the smaller the
// slices, the fewer the slabs: at most one per MiB of a slice, but 2 for any
// read of 8 GiB or more. Measured on 48 cores, Java 8, the 67 GB TIFF of
// 8 MB slices read natively in 5.4 s in one piece, 4.8-5.1 s in 2 slabs,
// 4.7-4.8 s in 4 and 5.2-5.3 s in 8, its first open peaking at 197, 167, 150
// and 143 GB; the 10,000 slices in 1.3-1.5 s in one piece and 1.5 s in 2.
uint64_t tiffSlabSlices(const Request& r) {
	const uint64_t sliceBytes = r.sliceBytes(), bytes = r.slices * sliceBytes;
	uint64_t slabs = bytes / (slabOverride > 0 ? slabOverride : leastTiffSlabBytes);
	if (slabs > maxTiffSlabs) slabs = maxTiffSlabs;
	const uint64_t spread = sliceBytes / sliceBytesPerSlab > 2 ? sliceBytes / sliceBytesPerSlab : 2;
	if (slabOverride == 0 && slabs > spread) slabs = spread;
	if (slabs <= 1) return r.slices;
	return (r.slices + slabs - 1) / slabs;
}

// Reads r's slices as stored and hands them to deliver(buf, s0, s1) (see
// readImageJSlabs): an ImageJ stack a slab at a time through raw reads, any
// other file through cpp-tiff, a large read a slab at a time through one
// reused buffer (tiffSlabSlices), a small one in one piece into a buffer
// cpp-tiff allocates. False with a Java exception pending on failure.
template <typename Deliver>
bool readSlabs(JNIEnv* env, const Request& r, const ImageJStack& s, Deliver deliver) {
	if (s.found) return readImageJSlabs(env, r, s, deliver);
	const uint64_t sliceBytes = r.sliceBytes(), per = tiffSlabSlices(r);
	const double t0 = now();
	void* buf = nullptr;
#ifdef _WIN32
	pfv::roomForBuffer(per * sliceBytes);
#endif
	if (per < r.slices && (buf = malloc((size_t)(per * sliceBytes))) == nullptr) {
		pfv::throwRuntime(env, "Not enough native memory to read the TIFF");
		return false;
	}
	bool ok = true;
	uint64_t slabs = 0;
	double tRead = 0, tDeliver = 0;
	for (uint64_t s0 = 0; s0 < r.slices && ok; s0 += per, slabs++) {
		if (r.stop.ends(env)) {
			ok = false;
			break;
		}
		const uint64_t s1 = s0 + per < r.slices ? s0 + per : r.slices;
		const double a = now();
		void* got = readTiffParallelInfo(r.path.c_str(), r.info, buf, 0, { r.zStart + s0, r.zStart + s1 });
		const double b = now();
		if (got == nullptr) {
			pfv::throwRuntime(env, readFailed);
			ok = false;
		}
		else {
			buf = got;
			ok = deliver(buf, s0, s1);
		}
		tRead += b - a;
		tDeliver += now() - b;
	}
	// After the read, not before: a file put in place of this one before or
	// during the read is there now, whatever the file system still says of its
	// times. (What cpp-tiff makes of a wrong place is an error or other pixels,
	// both dropped here.) TiffImage.java then reads again without places.
	if (ok && !r.places.empty() && !placesHold(r.path, r.places, r.zStart, r.zStart + r.slices)) {
		pfv::throwRuntime(env, "The TIFF's directories are no longer where they were");
		ok = false;
	}
	const double t1 = now();
	releaseAfter(env, buf, per * sliceBytes);
	if (timing())
		fprintf(stderr, "    [native tiff] cpp-tiff read in %llu slab(s) through a %.2f GB buffer: reads %.3f s, into Java planes %.3f s, free %.3f s, total %.3f s (%.2f GB, threads %d)\n",
			(unsigned long long)slabs, per * sliceBytes / 1e9, tRead, tDeliver, now() - t1, now() - t0, r.slices * sliceBytes / 1e9, omp_get_max_threads());
	return ok;
}

// r's slices into Java planes of D, each sample converted by conv
template <typename S, typename D, typename Conv>
jobjectArray readConverted(JNIEnv* env, const Request& r, const ImageJStack& s, jobjectArray dest, Conv conv) {
	// (before the planes are allocated: a crafted images= count made as many.
	// For a stack cpp-tiff reads, the slices could start no earlier than the
	// file: a read past its end fails here, the rest where cpp-tiff checks.)
	if (r.info.imageJ && !holdsRead(env, r, s)) return nullptr;
	jobjectArray out = planesFor<D>(env, r, r.planes(), dest);
	if (out == nullptr) return nullptr;
	const bool ok = readSlabs(env, r, s, [&](const void* buf, uint64_t s0, uint64_t s1) {
		return slabToJava<S, D>(env, r, buf, s0, s1, out, conv);
	});
	return ok ? out : nullptr;
}

template <typename T>
jobjectArray readTiff(JNIEnv* env, jstring fileName, jlongArray jInfo, jlong zStart, jlong zEnd, jobjectArray dest) {
	pfv::endTeamWithThread();
	Request r;
	if (!request(env, fileName, jInfo, zStart, zEnd, sizeof(T), r)) return nullptr;
	const pfv::ThreadCap cap(threadsFor(r.info, zStart, zEnd));
	const ImageJStack s = imageJStack(r);
	if (s.found && r.info.samples == 1) return readIntoPlanes<T>(env, r, s, dest);
	return readConverted<T, T>(env, r, s, dest, pfv::Cast<T, T>());
}

// Signed integers: XOR-shift the sign bit into the unsigned range ImageJ
// expects; a Java-side calibration maps the values back.
template <typename UnsignedT, typename JavaT>
jobjectArray readTiffShifted(JNIEnv* env, jstring fileName, jlongArray jInfo, jlong zStart, jlong zEnd,
	UnsignedT mask, jobjectArray dest)
{
	pfv::endTeamWithThread();
	Request r;
	if (!request(env, fileName, jInfo, zStart, zEnd, sizeof(UnsignedT), r)) return nullptr;
	const pfv::ThreadCap cap(threadsFor(r.info, zStart, zEnd));
	return readConverted<UnsignedT, JavaT>(env, r, imageJStack(r), dest, pfv::XorSign<UnsignedT, JavaT>{ mask });
}

// 32- and 64-bit integers and doubles are converted to float: ImageJ shows
// no other numeric types.
template <typename NativeT>
jobjectArray readTiffAsFloat(JNIEnv* env, jstring fileName, jlongArray jInfo, jlong zStart, jlong zEnd, jobjectArray dest) {
	pfv::endTeamWithThread();
	Request r;
	if (!request(env, fileName, jInfo, zStart, zEnd, sizeof(NativeT), r)) return nullptr;
	const pfv::ThreadCap cap(threadsFor(r.info, zStart, zEnd));
	return readConverted<NativeT, float>(env, r, imageJStack(r), dest, pfv::Cast<NativeT, float>());
}

} // namespace

#define PFV_TIFF_READ_ARGS (JNIEnv* env, jobject, jstring fileName, jlongArray info, jlong zStart, jlong zEnd, jobjectArray dest)

JNIEXPORT jobjectArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_parallelReadTiffUINT8 PFV_TIFF_READ_ARGS
{
	return readTiff<int8_t>(env, fileName, info, zStart, zEnd, dest);
}

JNIEXPORT jobjectArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_parallelReadTiffUINT16 PFV_TIFF_READ_ARGS
{
	return readTiff<int16_t>(env, fileName, info, zStart, zEnd, dest);
}

JNIEXPORT jobjectArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_parallelReadTiffFLOAT PFV_TIFF_READ_ARGS
{
	return readTiff<float>(env, fileName, info, zStart, zEnd, dest);
}

// 64-bit images are converted to float: ImageStack has no double support.
JNIEXPORT jobjectArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_parallelReadTiffDOUBLE PFV_TIFF_READ_ARGS
{
	return readTiffAsFloat<double>(env, fileName, info, zStart, zEnd, dest);
}

// Signed 8-bit images, shifted into 0-255 (a Java-side calibration maps back).
JNIEXPORT jobjectArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_parallelReadTiffINT8 PFV_TIFF_READ_ARGS
{
	return readTiffShifted<uint8_t, int8_t>(env, fileName, info, zStart, zEnd, (uint8_t)0x80u, dest);
}

// Signed 16-bit images, shifted into 0-65535 (ImageJ's signed-16 convention).
JNIEXPORT jobjectArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_parallelReadTiffINT16 PFV_TIFF_READ_ARGS
{
	return readTiffShifted<uint16_t, int16_t>(env, fileName, info, zStart, zEnd, (uint16_t)0x8000u, dest);
}

JNIEXPORT jobjectArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_parallelReadTiffINT32 PFV_TIFF_READ_ARGS
{
	return readTiffAsFloat<int32_t>(env, fileName, info, zStart, zEnd, dest);
}

JNIEXPORT jobjectArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_parallelReadTiffUINT32 PFV_TIFF_READ_ARGS
{
	return readTiffAsFloat<uint32_t>(env, fileName, info, zStart, zEnd, dest);
}

// ImageJ has no 64-bit integer type; converted to float like doubles are.
JNIEXPORT jobjectArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_parallelReadTiffINT64 PFV_TIFF_READ_ARGS
{
	return readTiffAsFloat<int64_t>(env, fileName, info, zStart, zEnd, dest);
}

JNIEXPORT jobjectArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_parallelReadTiffUINT64 PFV_TIFF_READ_ARGS
{
	return readTiffAsFloat<uint64_t>(env, fileName, info, zStart, zEnd, dest);
}

// 8-bit RGB/RGBA (interleaved or planar), packed into ImageJ int-based RGB
// pixels: one plane per slice.
JNIEXPORT jobjectArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_parallelReadTiffRGB8 PFV_TIFF_READ_ARGS
{
	pfv::endTeamWithThread();
	Request r;
	if (!request(env, fileName, info, zStart, zEnd, 1, r)) return nullptr;
	if (r.info.samples < 3) {
		pfv::throwRuntime(env, "The TIFF is not an RGB image");
		return nullptr;
	}
	const pfv::ThreadCap cap(threadsFor(r.info, zStart, zEnd));
	const ImageJStack s = imageJStack(r);
	if (r.info.imageJ && !holdsRead(env, r, s)) return nullptr; // before the planes are allocated, as in readConverted
	jobjectArray out = planesFor<int32_t>(env, r, r.slices, dest);
	if (out == nullptr) return nullptr;
	const bool ok = readSlabs(env, r, s, [&](const void* buf, uint64_t s0, uint64_t s1) {
		return rgbSlabToJava(env, r, buf, s0, s1, out);
	});
	return ok ? out : nullptr;
}

// For tests: the most bytes of slices a read of an ImageJ stack converts
// through its native buffer at once (at least one slice), and the least a
// slab of a cpp-tiff read holds, then cut into slabs whatever its slices'
// size; 0 or less: the defaults (1 GiB and 4 GiB, see tiffSlabSlices).
JNIEXPORT void JNICALL Java_edu_abc_berkeley_ParallelReadNative_setTiffSlabBytes
	(JNIEnv*, jclass, jlong bytes)
{
	slabOverride = bytes > 0 ? (uint64_t)bytes : 0;
}

#ifdef _WIN32

// For tests: see ParallelReadNative.java
JNIEXPORT void JNICALL Java_edu_abc_berkeley_ParallelReadNative_freedAsideForTests
	(JNIEnv*, jclass, jlong least, jlong physical, jlong promised, jint holdMillis)
{
	pfv::FreedAside& a = pfv::freedAside();
	AcquireSRWLockExclusive(&a.lock);
	a.least = least > 0 ? (uint64_t)least : pfv::FreedAside::defaultLeast;
	a.physical = physical;
	a.promised = promised;
	a.hold = (DWORD)holdMillis;
	ReleaseSRWLockExclusive(&a.lock);
}

JNIEXPORT jlongArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_freedAside
	(JNIEnv* env, jclass)
{
	pfv::FreedAside& a = pfv::freedAside();
	AcquireSRWLockExclusive(&a.lock);
	const jlong v[3] = { (jlong)a.bytes, (jlong)a.count, (jlong)a.waits };
	ReleaseSRWLockExclusive(&a.lock);
	jlongArray out = env->NewLongArray(3);
	if (out != nullptr) env->SetLongArrayRegion(out, 0, 3, v);
	return out;
}

#endif

// The most threads the native reads of the calling thread use from now on
// (OpenMP keeps it per thread): readers of a folder's files opened at once
// share the cores. 0 or less: every core again.
JNIEXPORT void JNICALL Java_edu_abc_berkeley_ParallelReadNative_limitThreads
	(JNIEnv*, jclass, jint threads)
{
	omp_set_num_threads(threads > 0 ? (int)threads : omp_get_num_procs());
}

// Raises a StopFlag's int (see stop_flag.h)
JNIEXPORT void JNICALL Java_edu_abc_berkeley_ParallelReadNative_raiseStopFlag
	(JNIEnv* env, jclass, jobject flag)
{
	int32_t* f = flag == nullptr ? nullptr : (int32_t*)env->GetDirectBufferAddress(flag);
	if (f != nullptr) __atomic_store_n(f, 1, __ATOMIC_RELAXED);
}

// For tests: the 8.3 short form Windows gives the path of a file or folder
// that exists (see pfv::win::shortPath), or null if it gives none or
// elsewhere than on Windows.
JNIEXPORT jstring JNICALL Java_edu_abc_berkeley_ParallelReadNative_shortPathName
	(JNIEnv* env, jclass, jstring path)
{
#ifdef _WIN32
	if (path == nullptr) return nullptr;
	const jsize n = env->GetStringLength(path);
	std::wstring w((size_t)n, L'\0'), s;
	if (n > 0) env->GetStringRegion(path, 0, n, (jchar*)&w[0]);
	if (env->ExceptionCheck() || !pfv::win::shortPath(w, s)) return nullptr;
	return env->NewString((const jchar*)s.data(), (jsize)s.size());
#else
	(void)env;
	(void)path;
	return nullptr;
#endif
}

// The most threads the native reads of the calling thread use (for tests).
JNIEXPORT jint JNICALL Java_edu_abc_berkeley_ParallelReadNative_threadLimit
	(JNIEnv*, jclass)
{
	return (jint)omp_get_max_threads();
}

namespace {

// One open and one walk of the file's directories; see the top of this file.
// With places, where each directory starts follows the fields, for a file of
// several whose directories the walk all found. With checked, only if they
// hold as the file is now, which takes another open: the links of a file that
// lead back, or nowhere, never do, and each read by its places would fail.
jlongArray describe(JNIEnv* env, jstring fileName, bool places, bool checked = false) {
	pfv::endTeamWithThread();
	pfv::NativePath path;
	if (!pfv::nativePath(env, fileName, path)) return nullptr;
	TiffInfo info;
	const uint8_t failed = getTiffInfo(path.native.c_str(), info);
	if (failed) {
		pfv::throwRuntime(env, "The file cannot be opened as a TIFF");
		return nullptr;
	}
	jlong v[I_COUNT];
	v[I_WIDTH] = (jlong)info.x;
	v[I_HEIGHT] = (jlong)info.y;
	v[I_SLICES] = (jlong)info.z;
	v[I_DIRECTORIES] = (jlong)info.directories;
	v[I_BITS] = (jlong)info.bits;
	v[I_SAMPLES] = (jlong)info.samples;
	v[I_SAMPLE_FORMAT] = (jlong)info.sampleFormat;
	v[I_STRIP_SIZE] = (jlong)info.stripSize;
	v[I_COMPRESSION] = (jlong)info.compression;
	v[I_PLANAR] = info.planar ? 1 : 0;
	v[I_TILED] = info.tiled ? 1 : 0;
	v[I_IMAGEJ] = info.imageJ ? 1 : 0;
	v[I_IMAGEJ_IMAGES] = (jlong)info.imageJImages;
	v[I_DATA_OFFSET] = info.imageJ && info.z > 1 ? imageJDataOffset(path.native) : -1;
	const jsize n = places && info.directories > 1 && info.offsets.size() == info.directories
		&& (!checked || placesHold(path.native, info.offsets, 0, 1)) ? (jsize)info.offsets.size() : 0;
	jlongArray out = env->NewLongArray(I_COUNT + n);
	if (out == nullptr) return nullptr;
	env->SetLongArrayRegion(out, 0, I_COUNT, v);
	if (n > 0) env->SetLongArrayRegion(out, I_COUNT, n, reinterpret_cast<const jlong*>(info.offsets.data()));
	return out;
}

} // namespace

JNIEXPORT jlongArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_getTiffInfo
	(JNIEnv* env, jobject, jstring fileName)
{
	return describe(env, fileName, false);
}

JNIEXPORT jlongArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_getTiffInfoAndPlaces
	(JNIEnv* env, jobject, jstring fileName)
{
	return describe(env, fileName, true, true);
}

JNIEXPORT jlongArray JNICALL Java_edu_abc_berkeley_ParallelReadNative_getTiffInfoAndPlacesUnchecked
	(JNIEnv* env, jobject, jstring fileName)
{
	return describe(env, fileName, true);
}
