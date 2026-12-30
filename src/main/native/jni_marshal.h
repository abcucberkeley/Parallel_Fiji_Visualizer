#ifndef PFV_JNI_MARSHAL_H
#define PFV_JNI_MARSHAL_H

#include <jni.h>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include <omp.h>

// GCC's OpenMP on macOS (see endTeamWithThread); another compiler's is not
// meant: LLVM's may end every thread's team where GCC's ends only the caller's
#if defined(__APPLE__) && !defined(__clang__)
#define PFV_TEAMS_END_FIRST
#include <dlfcn.h>
#endif

#ifdef _WIN32
// For the short forms of paths (see nativePath), without windows.h's min and
// max macros or its rarely used headers
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif

// Shared helpers for moving image data between JNI arrays and native buffers.
// Header-only on purpose: it must not include anything from cpp-tiff or
// cpp-zarr -- both install a helperfunctions.h with the same include guard, so
// each translation unit may only see one upstream's headers (see CMakeLists).

namespace pfv {

template <typename T> struct JniArrayTraits;

template <> struct JniArrayTraits<int8_t> {
	using ArrayType = jbyteArray;
	static constexpr const char* sliceClass = "[B";
	static ArrayType newArray(JNIEnv* env, jsize n) { return env->NewByteArray(n); }
};

template <> struct JniArrayTraits<int16_t> {
	using ArrayType = jshortArray;
	static constexpr const char* sliceClass = "[S";
	static ArrayType newArray(JNIEnv* env, jsize n) { return env->NewShortArray(n); }
};

template <> struct JniArrayTraits<float> {
	using ArrayType = jfloatArray;
	static constexpr const char* sliceClass = "[F";
	static ArrayType newArray(JNIEnv* env, jsize n) { return env->NewFloatArray(n); }
};

template <> struct JniArrayTraits<int32_t> {
	using ArrayType = jintArray;
	static constexpr const char* sliceClass = "[I";
	static ArrayType newArray(JNIEnv* env, jsize n) { return env->NewIntArray(n); }
};

// The UTF-8 of n UTF-16 units, surrogate pairs combined into one character
// (JNI's GetStringUTFChars gives Java's modified UTF-8 instead: each half of
// a pair on its own, which names no file). A lone surrogate becomes '?', as
// Java's own UTF-8 encoder writes it in the file names it makes.
inline std::string utf8Of(const jchar* s, size_t n) {
	std::string out;
	out.reserve(n);
	for (size_t i = 0; i < n; i++) {
		uint32_t c = s[i];
		if (c >= 0xD800 && c <= 0xDBFF && i + 1 < n && s[i + 1] >= 0xDC00 && s[i + 1] <= 0xDFFF)
			c = 0x10000 + ((c - 0xD800) << 10) + (uint32_t)(s[++i] - 0xDC00);
		else if (c >= 0xD800 && c <= 0xDFFF)
			c = '?';
		if (c < 0x80) {
			out += (char)c;
		}
		else if (c < 0x800) {
			out += (char)(0xC0 | (c >> 6));
			out += (char)(0x80 | (c & 0x3F));
		}
		else if (c < 0x10000) {
			out += (char)(0xE0 | (c >> 12));
			out += (char)(0x80 | ((c >> 6) & 0x3F));
			out += (char)(0x80 | (c & 0x3F));
		}
		else {
			out += (char)(0xF0 | (c >> 18));
			out += (char)(0x80 | ((c >> 12) & 0x3F));
			out += (char)(0x80 | ((c >> 6) & 0x3F));
			out += (char)(0x80 | (c & 0x3F));
		}
	}
	return out;
}

// Whether the n UTF-16 units of s hold a lone surrogate: a D800-DBFF unit not
// followed by a DC00-DFFF unit, or a DC00-DFFF unit on its own. Such text
// has no UTF-8 (utf8Of writes '?' for it).
template <typename Unit> inline bool hasLoneSurrogate(const Unit* s, size_t n) {
	for (size_t i = 0; i < n; i++) {
		const uint32_t c = (uint32_t)s[i];
		if (c >= 0xD800 && c <= 0xDBFF && i + 1 < n && (uint32_t)s[i + 1] >= 0xDC00 && (uint32_t)s[i + 1] <= 0xDFFF)
			i++;
		else if (c >= 0xD800 && c <= 0xDFFF)
			return true;
	}
	return false;
}

// The UTF-16 of the UTF-8 text s; a byte that does not start a valid UTF-8
// sequence becomes U+FFFD.
inline std::vector<jchar> utf16Of(const std::string& s) {
	std::vector<jchar> out;
	out.reserve(s.size());
	for (size_t i = 0; i < s.size();) {
		const unsigned char b = (unsigned char)s[i];
		uint32_t c;
		size_t len;
		if (b < 0x80) { c = b; len = 1; }
		else if (b >= 0xC2 && b <= 0xDF) { c = b & 0x1Fu; len = 2; }
		else if (b >= 0xE0 && b <= 0xEF) { c = b & 0x0Fu; len = 3; }
		else if (b >= 0xF0 && b <= 0xF4) { c = b & 0x07u; len = 4; }
		else { c = 0; len = 0; }
		bool ok = len > 0 && i + len <= s.size();
		for (size_t k = 1; ok && k < len; k++) {
			const unsigned char t = (unsigned char)s[i + k];
			ok = (t & 0xC0) == 0x80;
			c = (c << 6) | (t & 0x3Fu);
		}
		// (overlong forms, surrogates and values past U+10FFFF are not UTF-8)
		ok = ok && !(len == 3 && c < 0x800) && !(len == 4 && (c < 0x10000 || c > 0x10FFFF)) && !(c >= 0xD800 && c <= 0xDFFF);
		if (!ok) {
			out.push_back(0xFFFD);
			i++;
			continue;
		}
		if (c >= 0x10000) {
			out.push_back((jchar)(0xD800 + ((c - 0x10000) >> 10)));
			out.push_back((jchar)(0xDC00 + ((c - 0x10000) & 0x3FF)));
		}
		else {
			out.push_back((jchar)c);
		}
		i += len;
	}
	return out;
}

// Throw a java.lang.RuntimeException (no-op if an exception is already
// pending). msg is UTF-8, as the paths in it are: ThrowNew would read it as
// modified UTF-8, which differs for characters outside the BMP.
inline void throwRuntime(JNIEnv* env, const std::string& msg) {
	if (env->ExceptionCheck()) return;
	jclass cls = env->FindClass("java/lang/RuntimeException");
	if (cls == nullptr) return;
	const std::vector<jchar> text = utf16Of(msg);
	const jchar none = 0;
	jstring jmsg = env->NewString(text.empty() ? &none : text.data(), (jsize)text.size());
	jmethodID init = jmsg == nullptr ? nullptr : env->GetMethodID(cls, "<init>", "(Ljava/lang/String;)V");
	jobject e = init == nullptr ? nullptr : env->NewObject(cls, init, jmsg);
	// (when one of these fails, an OutOfMemoryError is pending instead)
	if (e != nullptr) {
		env->Throw((jthrowable)e);
		env->DeleteLocalRef(e);
	}
	if (jmsg != nullptr) env->DeleteLocalRef(jmsg);
	env->DeleteLocalRef(cls);
}

inline void throwRuntime(JNIEnv* env, const char* msg) {
	throwRuntime(env, std::string(msg != nullptr ? msg : ""));
}

// A path from Java as the JNI functions hand it to cpp-tiff, cpp-zarr and
// RawFile (native), and as it was given, in UTF-8 (utf8).
struct NativePath {
	std::string utf8, native;

	// msg with the path as the libraries had it put back as it was given
	// (cpp-zarr's messages hold the paths it was handed)
	std::string readable(const std::string& msg) const {
		if (native.empty() || native == utf8) return msg;
		std::string out;
		size_t from = 0;
		for (size_t at; (at = msg.find(native, from)) != std::string::npos; from = at + native.size())
			out.append(msg, from, at - from).append(utf8);
		return out.append(msg, from, std::string::npos);
	}
};

#ifdef _WIN32
namespace win {

// The 8.3 short form of the path w of a file or folder that exists. Where
// the volume keeps no short name for a component, Windows gives that
// component as it is.
inline bool shortPath(const std::wstring& w, std::wstring& out) {
	const DWORD n = GetShortPathNameW(w.c_str(), nullptr, 0);
	if (n == 0) return false;
	std::wstring s((size_t)n, L'\0');
	const DWORD got = GetShortPathNameW(w.c_str(), &s[0], n);
	if (got == 0 || got >= n) return false;
	s.resize(got);
	out.swap(s);
	return true;
}

// The short form of w (see shortPath), or for a file not made yet (a save),
// the short form of the deepest folder of it that exists followed by the rest
// of w as it is.
inline bool shortPathOf(const std::wstring& w, std::wstring& out) {
	if (shortPath(w, out)) return true;
	for (size_t end = w.find_last_of(L"\\/"); end != std::wstring::npos && end > 0; end = w.find_last_of(L"\\/", end - 1)) {
		std::wstring parent = w.substr(0, end), s;
		if (parent.back() == L':') parent += L'\\'; // a drive's root
		if (!shortPath(parent, s)) continue;
		if (s.back() != L'\\' && s.back() != L'/') s += L'\\';
		out = s + w.substr(end + 1);
		return true;
	}
	return false;
}

} // namespace win
#endif

// The path as the libraries are to open it: false, with a RuntimeException
// pending, if it cannot be passed to them. Every JNI function that takes a
// path converts it here, RawFile's reads included, so all open the same file.
//
// It is standard UTF-8 (not JNI's modified UTF-8) on every platform. Since
// 1.8.0, cpp-tiff and cpp-zarr open paths on Windows with wide-character
// calls after decoding them as UTF-8, and RawFile does the same. A path must
// be valid UTF-8 there: the libraries read anything else in the ANSI code
// page, where its bytes can name another file. A Java path with a lone
// surrogate has no UTF-8; on Windows, where file names can hold one, it goes
// as its 8.3 short form (for a file not made yet, that of its deepest
// existing folder followed by the rest) if that has none, and is refused
// otherwise, with a message saying what to do.
inline bool nativePath(JNIEnv* env, jstring path, NativePath& out) {
	if (path == nullptr) {
		throwRuntime(env, "No file name was given");
		return false;
	}
	const jsize n = env->GetStringLength(path);
	std::vector<jchar> u((size_t)n + 1, 0);
	if (n > 0) env->GetStringRegion(path, 0, n, u.data());
	if (env->ExceptionCheck()) return false;
	out.utf8 = utf8Of(u.data(), (size_t)n);
	for (jsize i = 0; i < n; i++) {
		if (u[(size_t)i] == 0) {
			// C would take the path to end there, at another file
			throwRuntime(env, "The path \"" + out.utf8 + "\" holds a NUL character, which no file name can hold");
			return false;
		}
	}
#ifdef _WIN32
	if (!hasLoneSurrogate(u.data(), (size_t)n)) {
		out.native = out.utf8;
		return true;
	}
	const std::wstring w(u.begin(), u.begin() + n);
	std::wstring s;
	if (win::shortPathOf(w, s) && !hasLoneSurrogate(s.data(), s.size())) {
		const std::vector<jchar> su(s.begin(), s.end());
		out.native = utf8Of(su.data(), su.size());
		return true;
	}
	out.native.clear();
	throwRuntime(env, out.utf8 + ": the name of a folder or file in this path has characters that Windows cannot pass to "
		"the TIFF and Zarr readers and writers in this version of the plugin. Rename the folder or file, or move the file "
		"to a folder whose path has none of them.");
	return false;
#else
	out.native = out.utf8;
	return true;
#endif
}

// Called from JNI_OnLoad of each JNI library. cpp-tiff and cpp-zarr each link
// a private copy of the C++ runtime (-static-libstdc++), and on macOS and
// Windows of GCC's unwinder too (-static-libgcc); our libraries took theirs
// from libcppTiff's exported copy up to 1.7.3, and since 1.8.0, which exports
// none of it on Linux and macOS, link their own. A cpp-zarr exception could
// therefore be unwound by cpp-zarr's unwinder but handled in our frames by
// cpp-tiff's personality routine, whose unwinder helpers (GCC < 14) fill their
// register-size table only the first time their own unwinder runs; until then
// they abort the process. Throwing and catching once here fills that table.
// Since cpp-tiff and cpp-zarr v1.7.3, every library here unwinds with the
// system's shared libgcc_s on Linux, where this is no longer needed.
inline void primeUnwinder() {
	try {
		throw 0;
	}
	catch (int) {
	}
}

// cpp-zarr throws std::string codes such as "metadataFileMissing:<path>" or
// "metadataUnsupported:<reason>"; turn them into messages a user can act on.
inline std::string zarrError(const std::string& code) {
	const size_t colon = code.find(':');
	const std::string kind = code.substr(0, colon);
	const std::string detail = colon == std::string::npos ? "" : code.substr(colon + 1);
	if (kind == "metadataFileMissing" || kind == "cannotOpenZarray")
		return "No Zarr metadata found" + (detail.empty() ? std::string() : " (" + detail + ")") + "; is this a Zarr array?";
	if (kind == "metadataIncomplete")
		return "The Zarr metadata is incomplete or invalid" + (detail.empty() ? std::string() : ": " + detail);
	if (kind == "metadataUnsupported" || kind == "zarrFormatUnsupported")
		return "This Zarr array is not supported" + (detail.empty() ? std::string() : ": " + detail);
	if (kind == "unsupportedCompressor")
		return "This Zarr array uses a compressor that is not supported";
	return "Zarr error: " + code;
}

// IEEE 754 half precision to float. Exact: every half value is a float.
inline float halfToFloat(uint16_t h) {
	const uint32_t sign = (uint32_t)(h & 0x8000u) << 16;
	uint32_t exponent = (h >> 10) & 0x1Fu;
	uint32_t mantissa = h & 0x3FFu;
	uint32_t bits;
	if (exponent == 0x1Fu) {
		bits = sign | 0x7F800000u | (mantissa << 13); // infinity or NaN
	}
	else if (exponent != 0) {
		bits = sign | ((exponent + 112) << 23) | (mantissa << 13); // rebias 15 -> 127
	}
	else if (mantissa == 0) {
		bits = sign; // +-0
	}
	else {
		exponent = 113; // subnormal: shift the leading 1 into the implicit bit
		while (!(mantissa & 0x400u)) {
			mantissa <<= 1;
			exponent--;
		}
		bits = sign | (exponent << 23) | ((mantissa & 0x3FFu) << 13);
	}
	float f;
	memcpy(&f, &bits, sizeof f);
	return f;
}

// bfloat16 is the top half of a float.
inline float bfloat16ToFloat(uint16_t b) {
	const uint32_t bits = (uint32_t)b << 16;
	float f;
	memcpy(&f, &bits, sizeof f);
	return f;
}

// Caps the threads of the OpenMP regions the calling thread starts while it
// lives: a read of a small file with every core spends longer starting the
// threads (each opening the file) than reading. It should cover a whole JNI
// call, so that call's regions keep one team size: libgomp ends threads when
// a region uses fewer than the last and starts new ones when it uses more.
class ThreadCap {
	int previous;
public:
	explicit ThreadCap(uint64_t threads) : previous(omp_get_max_threads()) {
		if (threads < (uint64_t)previous) omp_set_num_threads(threads > 0 ? (int)threads : 1);
	}
	~ThreadCap() { omp_set_num_threads(previous); }
	ThreadCap(const ThreadCap&) = delete;
	ThreadCap& operator=(const ThreadCap&) = delete;
};

// Has the OpenMP threads of the calling thread ended before it ends itself;
// every JNI call that can start some says so first. On macOS only: elsewhere
// it does nothing.
//
// Each thread that runs a parallel region gets OpenMP threads of its own, which
// wait for its next one. When it ends, GCC's libgomp ends them and frees what
// they share, without waiting until they are gone. On macOS the last of them can
// still be in the call that woke the ending thread: libgomp's gomp_sem_post
// (GCC's libgomp/config/posix/sem.c) unlocks first and then signals a condition
// variable that lies in the freed memory, and macOS's pthread_cond_signal
// writes to it. That can change a value in whatever has the memory by then: wrong
// data without a word, or a crash later, in any code. Linux's libgomp (futexes)
// and Windows' (winpthreads' semaphores) do not have that function.
//
// omp_pause_resource_all ends the calling thread's OpenMP threads too, but
// joins them before it frees anything, except the few whose handle libgomp read
// before macOS's pthread_create had stored it (about 1 in 100 when several
// threads read at once, so in one read of seven with eight of them; far fewer
// otherwise): those are not waited for, and each leaves about 16 KB behind. So this makes the fault far rarer, not
// impossible. It touches no other thread's, and does nothing where there are
// none.
//
// Called after every read it would start all threads anew for the next one, so
// a thread_local's destructor calls it, once, as the thread ends. macOS runs
// those before the pthread keys' destructors, one of which is libgomp's. That
// costs a thread that lasts nothing; of threads that end after one read, eight
// at once, 3 to 4 % fewer 8 MB TIFFs are read a second, and about 20 % fewer
// tiny Zarr planes.
#ifdef PFV_TEAMS_END_FIRST
struct TeamEnd {
	bool needed = false;
	~TeamEnd() { if (needed) omp_pause_resource_all(omp_pause_hard); }
};

inline void endTeamWithThread() {
	static thread_local TeamEnd end;
	end.needed = true;
}

// From JNI_OnLoad of each JNI library, with a function of its own: Java may
// unload it (with the class loader of the plugins) while threads live that will
// run the destructor above, so it stays loaded: by this handle, never closed.
inline void stayLoaded(const void* function) {
	Dl_info self;
	if (dladdr(function, &self) != 0) dlopen(self.dli_fname, RTLD_LAZY | RTLD_NOLOAD);
}
#else
inline void endTeamWithThread() {}
inline void stayLoaded(const void*) {}
#endif

// Copy n equally sized planes with all cores in ONE parallel region. Forking
// a region costs a thread wake-up (milliseconds once the OpenMP threads have
// gone to sleep), which dwarfed the copy of a 2 MB plane when done per plane:
// a 10000-slice stack spent ~30 s in wake-ups. Callers therefore batch planes.
// One core here copies at ~1.7 GB/s while 32 reach ~15 GB/s; tiny batches
// stay serial.
inline void copyPlanes(void* const* dst, const void* const* src, int64_t n, uint64_t bytes) {
	if (n <= 0 || bytes == 0) return;
	if ((uint64_t)n * bytes <= (1u << 20)) {
		for (int64_t k = 0; k < n; k++) memcpy(dst[k], src[k], (size_t)bytes);
		return;
	}
	const uint64_t chunk = 256u << 10;
	const int64_t chunksPerPlane = (int64_t)((bytes + chunk - 1) / chunk);
	const int64_t total = n * chunksPerPlane;
	#pragma omp parallel for schedule(static)
	for (int64_t c = 0; c < total; c++) {
		const int64_t k = c / chunksPerPlane;
		const uint64_t a = (uint64_t)(c % chunksPerPlane) * chunk;
		const uint64_t b = a + chunk < bytes ? a + chunk : bytes;
		memcpy((char*)dst[k] + a, (const char*)src[k] + a, (size_t)(b - a));
	}
}

// The most planes a batch pins: each holds a JNI local reference meanwhile
const uint64_t maxBatchPlanes = 4096;

// Planes per batch: about 256 MB, at least one plane, at most maxBatchPlanes.
inline uint64_t planesPerBatch(uint64_t sliceBytes) {
	const uint64_t target = 256u << 20;
	uint64_t n = sliceBytes == 0 ? maxBatchPlanes : target / sliceBytes;
	if (n < 1) n = 1;
	if (n > maxBatchPlanes) n = maxBatchPlanes;
	return n;
}

// Build a T[nSlices][sliceElems] Java array, filled by fill(dst, first,
// count), which must write planes [first, first + count) to dst[0..count).
// Slices are allocated a batch at a time, pinned with GetPrimitiveArrayCritical
// (nesting is allowed), filled by one call (one parallel region) and released;
// nothing but the critical get/release and fill runs while a batch is pinned.
// Set*ArrayRegion was single-threaded and could not take more than INT_MAX/2
// elements per call. With dest (a T[nSlices][sliceElems] allocated by the
// caller, e.g. from all cores at once) the planes are filled in place; a dest
// that does not match the image is rejected with an exception rather than
// written past.
template <typename T, typename Fill>
jobjectArray slicesToJavaWith(JNIEnv* env, uint64_t sliceElems, uint64_t nSlices, jobjectArray dest, Fill fill) {
	using Traits = JniArrayTraits<T>;
	jobjectArray outer = dest;
	if (dest == nullptr) {
		// (a Java array holds at most 2^31 - 1 elements: a cast count wrapped,
		// and 2^32 + 1 planes of a crafted images= count made an array of 1)
		if (nSlices > (uint64_t)INT32_MAX || sliceElems > (uint64_t)INT32_MAX) {
			throwRuntime(env, "The image has more planes, or more pixels in a plane, than a Java array can hold");
			return nullptr;
		}
		jclass sliceCls = env->FindClass(Traits::sliceClass);
		if (sliceCls == nullptr) return nullptr;
		outer = env->NewObjectArray((jsize)nSlices, sliceCls, nullptr);
		env->DeleteLocalRef(sliceCls);
		if (outer == nullptr) return nullptr;
	}
	else if ((uint64_t)env->GetArrayLength(dest) != nSlices) {
		throwRuntime(env, "Destination planes do not match the image slice count");
		return nullptr;
	}
	const uint64_t sliceBytes = sliceElems * sizeof(T);
	const uint64_t perBatch = planesPerBatch(sliceBytes);
	std::vector<typename Traits::ArrayType> arrays;
	std::vector<T*> dst;
	for (uint64_t start = 0; start < nSlices; start += perBatch) {
		const uint64_t end = start + perBatch < nSlices ? start + perBatch : nSlices;
		arrays.clear(); dst.clear();
		if (env->EnsureLocalCapacity((jint)(end - start) + 4) < 0) return nullptr;
		for (uint64_t i = start; i < end; i++) {
			typename Traits::ArrayType slice;
			if (dest == nullptr) {
				slice = Traits::newArray(env, (jsize)sliceElems);
				if (slice == nullptr) { // OutOfMemoryError already pending
					for (auto a : arrays) env->DeleteLocalRef(a);
					return nullptr;
				}
				env->SetObjectArrayElement(outer, (jsize)i, slice);
				if (env->ExceptionCheck()) { // stops at the exception, which stays pending
					env->DeleteLocalRef(slice);
					for (auto a : arrays) env->DeleteLocalRef(a);
					return nullptr;
				}
			}
			else {
				slice = (typename Traits::ArrayType)env->GetObjectArrayElement(dest, (jsize)i);
				if (slice == nullptr || (uint64_t)env->GetArrayLength(slice) != sliceElems) {
					if (slice != nullptr) env->DeleteLocalRef(slice);
					for (auto a : arrays) env->DeleteLocalRef(a);
					throwRuntime(env, "Destination plane has the wrong size for the image");
					return nullptr;
				}
			}
			arrays.push_back(slice);
		}
		for (size_t k = 0; k < arrays.size(); k++) {
			void* p = env->GetPrimitiveArrayCritical(arrays[k], nullptr);
			if (p == nullptr) {
				for (size_t j = 0; j < dst.size(); j++) env->ReleasePrimitiveArrayCritical(arrays[j], dst[j], 0);
				for (auto a : arrays) env->DeleteLocalRef(a);
				return nullptr;
			}
			dst.push_back((T*)p);
		}
		fill(dst.data(), start, (uint64_t)dst.size());
		for (size_t k = 0; k < dst.size(); k++) env->ReleasePrimitiveArrayCritical(arrays[k], dst[k], 0);
		for (auto a : arrays) env->DeleteLocalRef(a);
	}
	return outer;
}

// Fill the existing Java planes dest[idx[k]], k in [0, n), each of sliceElems
// elements, by fill(dst, k0, count), which must write planes idx[k0..k0+count)
// to dst[0..count). Pinned a batch at a time like slicesToJavaWith, the batch
// from k0 holding batch(k0) planes (at least one, at most maxBatchPlanes; the
// overload below pins about 256 MB at a time). Before each batch, stop (see
// stop_flag.h) says whether the read is to end, which it does with a Java
// exception pending and false returned; so do a plane of the wrong size and one
// that is missing (null). But if stop has planes left out, that is what null
// means, and fill gets a null pointer for the plane. A batch asks for each
// plane once: one that is taken away meanwhile is filled to the batch's end.
template <typename T, typename Fill, typename Batch, typename Stop>
bool fillJavaPlanes(JNIEnv* env, jobjectArray dest, uint64_t sliceElems, const uint64_t* idx, uint64_t n, const Stop& stop, Fill fill, Batch batch) {
	using Traits = JniArrayTraits<T>;
	std::vector<typename Traits::ArrayType> arrays;
	std::vector<T*> dst;
	for (uint64_t k0 = 0, k1; k0 < n; k0 = k1) {
		if (stop.ends(env)) return false;
		uint64_t perBatch = batch(k0);
		if (perBatch < 1) perBatch = 1;
		if (perBatch > maxBatchPlanes) perBatch = maxBatchPlanes;
		k1 = k0 + perBatch < n ? k0 + perBatch : n;
		arrays.clear(); dst.clear();
		if (env->EnsureLocalCapacity((jint)(k1 - k0) + 4) < 0) return false;
		for (uint64_t k = k0; k < k1; k++) {
			typename Traits::ArrayType slice = (typename Traits::ArrayType)env->GetObjectArrayElement(dest, (jsize)idx[k]);
			if (slice == nullptr && stop.leavesOut()) {
				arrays.push_back(nullptr);
				continue;
			}
			if (slice == nullptr || (uint64_t)env->GetArrayLength(slice) != sliceElems) {
				if (slice != nullptr) env->DeleteLocalRef(slice);
				for (auto a : arrays) env->DeleteLocalRef(a);
				throwRuntime(env, "Destination plane has the wrong size for the image");
				return false;
			}
			arrays.push_back(slice);
		}
		for (size_t j = 0; j < arrays.size(); j++) {
			if (arrays[j] == nullptr) {
				dst.push_back(nullptr);
				continue;
			}
			void* p = env->GetPrimitiveArrayCritical(arrays[j], nullptr);
			if (p == nullptr) {
				for (size_t i = 0; i < dst.size(); i++)
					if (dst[i] != nullptr) env->ReleasePrimitiveArrayCritical(arrays[i], dst[i], 0);
				for (auto a : arrays) env->DeleteLocalRef(a);
				return false;
			}
			dst.push_back((T*)p);
		}
		fill(dst.data(), k0, (uint64_t)dst.size());
		for (size_t j = 0; j < dst.size(); j++)
			if (dst[j] != nullptr) env->ReleasePrimitiveArrayCritical(arrays[j], dst[j], 0);
		for (auto a : arrays) env->DeleteLocalRef(a);
	}
	return true;
}

template <typename T, typename Fill, typename Stop>
bool fillJavaPlanes(JNIEnv* env, jobjectArray dest, uint64_t sliceElems, const uint64_t* idx, uint64_t n, const Stop& stop, Fill fill) {
	const uint64_t perBatch = planesPerBatch(sliceElems * sizeof(T));
	return fillJavaPlanes<T>(env, dest, sliceElems, idx, n, stop, fill, [perBatch](uint64_t) { return perBatch; });
}

// Build a T[nSlices][sliceElems] Java array from a native buffer holding the
// slices one after another, or with offsets, slice i at data + offsets[i]
// (so planes stored in another order need no reordering copy).
template <typename T>
jobjectArray slicesToJava(JNIEnv* env, const T* data, uint64_t sliceElems, uint64_t nSlices,
                          jobjectArray dest = nullptr, const uint64_t* offsets = nullptr) {
	const uint64_t sliceBytes = sliceElems * sizeof(T);
	std::vector<const void*> src;
	return slicesToJavaWith<T>(env, sliceElems, nSlices, dest, [&](T* const* dst, uint64_t first, uint64_t count) {
		src.clear();
		for (uint64_t k = 0; k < count; k++)
			src.push_back(data + (offsets != nullptr ? offsets[first + k] : (first + k) * sliceElems));
		copyPlanes((void* const*)dst, src.data(), (int64_t)count, sliceBytes);
	});
}

// Where planes lie in a native buffer: pixel (x, y) of plane p is element
// base[p] + x*sx + y*sy (x across a row of w pixels, y down h rows). They fill
// the rectangle of w x h pixels at (x0, y0) of planes whose rows are rowLength
// pixels long, or whole planes of w x h pixels when rowLength is 0 (as when
// the last three are left out): a Zarr read in bricks fills a part of each
// plane at a time.
struct PlaneLayout {
	uint64_t w, h, sx, sy;
	const uint64_t* base;
	uint64_t x0, y0, rowLength;
	uint64_t row() const { return rowLength != 0 ? rowLength : w; }
	// Where the rectangle starts in its planes
	uint64_t offset() const { return y0 * row() + x0; }
	// Whether the rectangle is one block in the buffer and in its planes
	bool contiguous() const { return (w == 1 || sx == 1) && (h == 1 || (sy == w && row() == w)); }
};

// Conversions of each element on its way into Java's arrays
template <typename S, typename D>
struct Cast {
	D operator()(S v) const { return (D)v; }
};

// Signed integers, XOR-shifted into the unsigned range ImageJ expects: +128
// for int8 (mask 0x80) and +32768 for int16 (mask 0x8000) are bitwise
// identical to flipping the sign bit. A Java-side calibration maps back.
template <typename S, typename D>
struct XorSign {
	S mask;
	D operator()(S v) const { return (D)(S)(v ^ mask); }
};

struct HalfToFloat {
	bool bfloat16;
	float operator()(uint16_t v) const { return bfloat16 ? bfloat16ToFloat(v) : halfToFloat(v); }
};

// Whether conv leaves elements as they are, so planes can be memcpy'd
template <typename Conv, typename S, typename D> struct PlainCopy { static const bool value = false; };
template <typename T> struct PlainCopy<Cast<T, T>, T, T> { static const bool value = true; };

// Whether fillPlanes turns S elements that conv makes D a block at a time:
// bytes, and except on Windows 16-bit elements copied as they are. For the
// others blocks are slower than one by one on some computers or for some sizes
// of plane; those of 16 bits are faster on Windows too, but the slowest tenth
// of the calls took up to twice as long there with two or more threads.
#ifdef _WIN32
const size_t largestTurned = 1;
#else
const size_t largestTurned = 2;
#endif
template <typename S, typename D, typename Conv> struct Turned {
	static const bool value = sizeof(S) == 1 || (sizeof(S) == 2 && largestTurned == 2 && PlainCopy<Conv, S, D>::value);
};

// Turns 8 x 8 elements of one or two bytes: the columns at s, ss apart, into
// rows at d, ds apart. Element i of the block, counted down the columns, goes
// to place i / 8 + i % 8 * 8: its index's 6 bits rotated by 3, which is three
// times a perfect shuffle of the whole block (its first half and its second
// half, an element of each in turn). One vector instruction does that for two
// registers. The columns go straight into the registers and the rows out of
// them: by way of an array GCC copies them in halves on Windows, and to load
// at once what was just stored in halves takes longer than all the rest.
// (PFV_NO_TURN_VECTORS: for tests)
#if defined(__GNUC__) && !defined(__clang__) && !defined(PFV_NO_TURN_VECTORS)
template <typename U> inline void turnBlock(const U* s, uint64_t ss, U* d, uint64_t ds) {
	typedef U V __attribute__((vector_size(16)));
	typedef U Anywhere __attribute__((vector_size(16), aligned(1), may_alias));
	typedef long long Two __attribute__((vector_size(16)));
	const int inOne = 16 / (int)sizeof(U), n = 64 / inOne;
	V a[8], b[8], low, high;
	for (int i = 0; i < inOne; i++) {
		low[i] = (U)(i / 2 + i % 2 * inOne);
		high[i] = (U)(inOne / 2 + i / 2 + i % 2 * inOne);
	}
	for (int i = 0; i < n; i++) {
		if (sizeof(U) == 1) { // two columns of 8 bytes
			long long one, other;
			memcpy(&one, s + 2 * i * ss, 8);
			memcpy(&other, s + (2 * i + 1) * ss, 8);
			const Two both = { one, other };
			a[i] = (V)both;
		}
		else a[i] = (V)*(const Anywhere*)(s + i * ss);
	}
	for (int shuffled = 0; shuffled < 3; shuffled++) {
		for (int i = 0; i < n / 2; i++) {
			b[2 * i] = __builtin_shuffle(a[i], a[i + n / 2], low);
			b[2 * i + 1] = __builtin_shuffle(a[i], a[i + n / 2], high);
		}
		for (int i = 0; i < n; i++) a[i] = b[i];
	}
	for (int i = 0; i < n; i++) {
		if (sizeof(U) == 1) {
			const Two both = (Two)a[i];
			const long long one = both[0], other = both[1];
			memcpy(d + 2 * i * ds, &one, 8);
			memcpy(d + (2 * i + 1) * ds, &other, 8);
		}
		else *(Anywhere*)(d + i * ds) = (Anywhere)a[i];
	}
}
#else
template <typename U> inline void turnBlock(const U* s, uint64_t ss, U* d, uint64_t ds) {
	for (int y = 0; y < 8; y++)
		for (int x = 0; x < 8; x++) memcpy(d + y * ds + x, s + y + x * ss, sizeof(U));
}
#endif

template <size_t bytes> struct UnsignedOf { typedef uint8_t type; };
template <> struct UnsignedOf<2> { typedef uint16_t type; };

// r[x + y * row] = conv(s[y + x * sx]) for the w x h elements of a tile, for
// what is Turned: a block at a time (see turnBlock), what is left over at its
// edges one by one. Elements that are converted are turned first.
template <typename S, typename D, typename Conv>
inline void turnTile(const S* s, uint64_t sx, D* d, uint64_t row, uint64_t w, uint64_t h, Conv conv) {
	typedef typename UnsignedOf<sizeof(S)>::type U;
	const uint64_t wide = w / 8 * 8, high = h / 8 * 8;
	for (uint64_t y = 0; y < high; y += 8)
		for (uint64_t x = 0; x < wide; x += 8) {
			const U* from = (const U*)(s + y + x * sx);
			D* to = d + y * row + x;
			if (PlainCopy<Conv, S, D>::value) {
				turnBlock<U>(from, sx, (U*)to, row);
				continue;
			}
			S turned[64];
			turnBlock<U>(from, sx, (U*)turned, 8);
			for (uint64_t j = 0; j < 8; j++)
				for (uint64_t i = 0; i < 8; i++) to[j * row + i] = conv(turned[j * 8 + i]);
		}
	for (uint64_t y = 0; y < h; y++)
		for (uint64_t x = y < high ? wide : 0; x < w; x++) d[y * row + x] = conv(s[y + x * sx]);
}

// Fill dst[0..count) with planes [first, first + count) of src laid out as L,
// converting every element with conv: straight into Java's (pinned) arrays,
// with no intermediate copy of the image. Contiguous planes go in blocks;
// rectangles whose rows are contiguous in src row by row; the others in 64x64
// tiles, which keep the reads of transposed planes (MATLAB's (y, x) layout,
// sx = h) in cache, and some types of those planes in blocks of 8x8 elements
// within the tiles (Turned). Fills of up to 1 MB stay on one thread (see
// copyPlanes).
// Planes left out (null) are dropped first, so that the threads share the rest.
template <typename S, typename D, typename Conv>
void fillPlanes(D* const* all, uint64_t first, uint64_t planes, const S* src, const PlaneLayout& L, Conv conv) {
	std::vector<D*> dst;
	std::vector<uint64_t> base;
	for (uint64_t p = 0; p < planes; p++)
		if (all[p] != nullptr) {
			dst.push_back(all[p]);
			base.push_back(L.base[first + p]);
		}
	const uint64_t count = dst.size();
	if (count == 0) return;
	const uint64_t n = L.w * L.h, row = L.row(), at = L.offset();
	const bool parallel = count * n * sizeof(D) > (1u << 20);
	const bool plain = PlainCopy<Conv, S, D>::value;
	if (L.contiguous() && plain) {
		// memcpy outruns an element loop (by up to 5% on some CPUs)
		std::vector<const void*> from(count);
		std::vector<void*> to(count);
		for (uint64_t p = 0; p < count; p++) {
			from[p] = src + base[p];
			to[p] = dst[p] + at;
		}
		copyPlanes(to.data(), from.data(), (int64_t)count, n * sizeof(D));
		return;
	}
	if (L.contiguous()) {
		const uint64_t block = 1u << 16, per = (n + block - 1) / block;
		const int64_t total = (int64_t)(count * per);
		#pragma omp parallel for schedule(static) if(parallel)
		for (int64_t k = 0; k < total; k++) {
			const uint64_t p = (uint64_t)k / per, i0 = ((uint64_t)k % per) * block, i1 = i0 + block < n ? i0 + block : n;
			const S* s = src + base[p];
			D* d = dst[p] + at;
			for (uint64_t i = i0; i < i1; i++) d[i] = conv(s[i]);
		}
		return;
	}
	const uint64_t B = 64, rowTiles = (L.h + B - 1) / B;
	const int64_t total = (int64_t)(count * rowTiles);
	if (L.w == 1 || L.sx == 1) {
		#pragma omp parallel for schedule(static) if(parallel)
		for (int64_t k = 0; k < total; k++) {
			const uint64_t p = (uint64_t)k / rowTiles, y0 = ((uint64_t)k % rowTiles) * B, y1 = y0 + B < L.h ? y0 + B : L.h;
			const S* s = src + base[p];
			D* d = dst[p] + at;
			for (uint64_t y = y0; y < y1; y++) {
				D* r = d + y * row;
				const S* sr = s + y * L.sy;
				if (plain) memcpy(r, sr, (size_t)(L.w * sizeof(D)));
				else for (uint64_t x = 0; x < L.w; x++) r[x] = conv(sr[x]);
			}
		}
		return;
	}
	#pragma omp parallel for schedule(static) if(parallel)
	for (int64_t k = 0; k < total; k++) {
		const uint64_t p = (uint64_t)k / rowTiles, y0 = ((uint64_t)k % rowTiles) * B, y1 = y0 + B < L.h ? y0 + B : L.h;
		const S* s = src + base[p];
		D* d = dst[p] + at;
		for (uint64_t x0 = 0; x0 < L.w; x0 += B) {
			const uint64_t x1 = x0 + B < L.w ? x0 + B : L.w;
			// (A tile without a whole block is quicker the other way)
			if (Turned<S, D, Conv>::value && L.sy == 1 && x1 - x0 >= 8 && y1 - y0 >= 8) {
				turnTile(s + y0 + x0 * L.sx, L.sx, d + y0 * row + x0, row, x1 - x0, y1 - y0, conv);
				continue;
			}
			for (uint64_t y = y0; y < y1; y++) {
				D* r = d + y * row;
				const S* sr = s + y * L.sy;
				for (uint64_t x = x0; x < x1; x++) r[x] = conv(sr[x * L.sx]);
			}
		}
	}
}

// Whether slices holds nSlices primitive arrays of sliceElems elements of
// elemBytes bytes each, which the copy below reads without looking; if not,
// a RuntimeException saying what is wrong is pending. (A virtual stack has no
// array of planes: handed one as null, the JVM would crash.)
inline bool checkSlices(JNIEnv* env, jobjectArray slices, uint64_t sliceElems,
                        uint64_t nSlices, uint64_t elemBytes) {
	if (slices == nullptr) {
		throwRuntime(env, "There are no planes to write (the image has none in memory)");
		return false;
	}
	const uint64_t given = (uint64_t)env->GetArrayLength(slices);
	if (given < nSlices) {
		throwRuntime(env, ("Expected " + std::to_string(nSlices) + " planes to write, got " + std::to_string(given)).c_str());
		return false;
	}
	// The primitive arrays whose elements have elemBytes bytes
	const char* names[2] = { nullptr, nullptr };
	if (elemBytes == 1) names[0] = "[B";
	else if (elemBytes == 2) { names[0] = "[S"; names[1] = "[C"; }
	else if (elemBytes == 4) { names[0] = "[F"; names[1] = "[I"; }
	else if (elemBytes == 8) { names[0] = "[D"; names[1] = "[J"; }
	jclass types[2] = { nullptr, nullptr };
	for (int k = 0; k < 2; k++)
		if (names[k] != nullptr && (types[k] = env->FindClass(names[k])) == nullptr) return false;
	bool ok = true;
	for (uint64_t i = 0; i < nSlices && ok; i++) {
		jobject slice = env->GetObjectArrayElement(slices, (jsize)i);
		if (slice == nullptr) {
			throwRuntime(env, ("Plane " + std::to_string(i + 1) + " to write is missing").c_str());
			ok = false;
			break;
		}
		const bool typed = (types[0] != nullptr && env->IsInstanceOf(slice, types[0])) ||
		                   (types[1] != nullptr && env->IsInstanceOf(slice, types[1]));
		if (!typed || (uint64_t)env->GetArrayLength((jarray)slice) != sliceElems) {
			throwRuntime(env, ("Plane " + std::to_string(i + 1) + " to write is not " + std::to_string(sliceElems) +
				" values of " + std::to_string(8 * elemBytes) + " bits").c_str());
			ok = false;
		}
		env->DeleteLocalRef(slice);
	}
	for (jclass t : types)
		if (t != nullptr) env->DeleteLocalRef(t);
	return ok;
}

// Copy the first nSlices planes of slices, each sliceBytes bytes, into buf:
// plane k to the plane-sized slot first + k * stride of buf. Batched and
// pinned like slicesToJava; the planes must have been checked (checkSlices).
// Returns false if a batch could not be pinned.
inline bool copySlicesTo(JNIEnv* env, jobjectArray slices, uint64_t sliceBytes, uint64_t nSlices,
                         void* buf, uint64_t first, uint64_t stride) {
	const uint64_t perBatch = planesPerBatch(sliceBytes);
	std::vector<jarray> arrays;
	std::vector<const void*> src;
	std::vector<void*> dst;
	for (uint64_t start = 0; start < nSlices; start += perBatch) {
		const uint64_t end = start + perBatch < nSlices ? start + perBatch : nSlices;
		arrays.clear(); src.clear(); dst.clear();
		if (env->EnsureLocalCapacity((jint)(end - start) + 4) < 0) return false;
		for (uint64_t i = start; i < end; i++) {
			jarray slice = (jarray)env->GetObjectArrayElement(slices, (jsize)i);
			if (slice == nullptr) {
				for (auto a : arrays) env->DeleteLocalRef(a);
				return false;
			}
			arrays.push_back(slice);
		}
		for (size_t k = 0; k < arrays.size(); k++) {
			void* p = env->GetPrimitiveArrayCritical(arrays[k], nullptr);
			if (p == nullptr) {
				for (size_t j = 0; j < src.size(); j++) env->ReleasePrimitiveArrayCritical(arrays[j], (void*)src[j], JNI_ABORT);
				for (auto a : arrays) env->DeleteLocalRef(a);
				return false;
			}
			src.push_back(p);
			dst.push_back((char*)buf + (first + (start + k) * stride) * sliceBytes);
		}
		copyPlanes(dst.data(), src.data(), (int64_t)src.size(), sliceBytes);
		for (size_t k = 0; k < src.size(); k++) env->ReleasePrimitiveArrayCritical(arrays[k], (void*)src[k], JNI_ABORT);
		for (auto a : arrays) env->DeleteLocalRef(a);
	}
	return true;
}

// Copy a Java T[nSlices][sliceElems] into one contiguous native buffer
// (malloc'd; the caller frees). elemBytes is the element size (1, 2 or 4);
// the copy itself is type-agnostic. Batched and pinned like slicesToJava.
// Planes that are missing or of another size or type are refused (see
// checkSlices): null is returned with a RuntimeException pending.
inline void* slicesToNative(JNIEnv* env, jobjectArray slices, uint64_t sliceElems,
                            uint64_t nSlices, uint64_t elemBytes) {
	if (!checkSlices(env, slices, sliceElems, nSlices, elemBytes)) return nullptr;
	const uint64_t sliceBytes = sliceElems * elemBytes;
	void* buf = malloc(sliceBytes * nSlices);
	if (buf == nullptr) return nullptr;
	if (!copySlicesTo(env, slices, sliceBytes, nSlices, buf, 0, 1)) {
		free(buf);
		return nullptr;
	}
	return buf;
}

// Copy the first nSlices planes of slices into buf, a native buffer of
// bufBytes bytes, plane k to the plane-sized slot first + k * stride (a run
// of a save holds the planes of its channels interleaved). Planes that are
// missing or of another size or type are refused as by slicesToNative, and so
// are slots past the end of buf: false is returned with a RuntimeException
// pending.
inline bool slicesIntoNative(JNIEnv* env, jobjectArray slices, uint64_t sliceElems, uint64_t nSlices,
                             uint64_t elemBytes, void* buf, uint64_t bufBytes, uint64_t first, uint64_t stride) {
	if (!checkSlices(env, slices, sliceElems, nSlices, elemBytes)) return false;
	const uint64_t sliceBytes = sliceElems * elemBytes;
	if (nSlices == 0) return true;
	// (the last slot first + (nSlices - 1) * stride, tested without overflowing)
	const uint64_t slots = sliceBytes == 0 ? 0 : bufBytes / sliceBytes;
	if (buf == nullptr || first >= slots || (nSlices > 1 && stride > (slots - 1 - first) / (nSlices - 1))) {
		throwRuntime(env, "The planes to write do not fit their native buffer");
		return false;
	}
	if (!copySlicesTo(env, slices, sliceBytes, nSlices, buf, first, stride)) {
		throwRuntime(env, "Could not reach the planes to write");
		return false;
	}
	return true;
}

} // namespace pfv

#endif
