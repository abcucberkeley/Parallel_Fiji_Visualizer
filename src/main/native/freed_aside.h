#ifndef PFV_FREED_ASIDE_H
#define PFV_FREED_ASIDE_H

// Windows only. Giving a big buffer's pages back takes Windows about 0.11 s a
// GB (Linux: 0.002), with one thread or eight, and the image that was read
// through it could be shown by then: so a thread of its own frees it.
//
// One buffer at a time: while one is being freed, the next is freed by its
// read, as every small one is. And only while there is memory for all that may
// want some before the thread is done, so that nothing fails, or makes Windows
// page, for a buffer that is as good as free.
//
// Header-only and free of upstream headers, like jni_marshal.h; its state is
// one for both of the library's source files.

#ifdef _WIN32

#include <jni.h>
#include <malloc.h>
#include <windows.h>
#include <cstdint>

namespace pfv {

struct FreedAside {
	// Smaller ones are freed at once, in less than 0.03 s
	static const uint64_t defaultLeast = (uint64_t)256 << 20;
	// Left free besides
	static const uint64_t reserve = (uint64_t)512 << 20;

	SRWLOCK lock;
	CONDITION_VARIABLE done;
	uint64_t bytes; // of the buffer being freed; 0: none
	void* buf;
	// For tests: see ParallelReadNative.freedAsideForTests
	uint64_t least;
	int64_t physical, promised;
	DWORD hold;
	uint64_t count, waits;
};

inline FreedAside& freedAside() {
	static FreedAside a = { SRWLOCK_INIT, CONDITION_VARIABLE_INIT, 0, nullptr, FreedAside::defaultLeast, -1, -1, 0, 0, 0 };
	return a;
}

// Whether the computer has so many bytes of memory free, and could promise
// so many more (with its page file)
inline bool hasFree(const FreedAside& a, uint64_t physical, uint64_t promised) {
	if (a.physical >= 0) return physical <= (uint64_t)a.physical && promised <= (uint64_t)a.promised;
	MEMORYSTATUSEX m;
	m.dwLength = sizeof(m);
	return GlobalMemoryStatusEx(&m) && m.ullAvailPhys >= physical && m.ullAvailPageFile >= promised;
}

// The bytes by which Java's heap may still grow; a negative number if it does
// not say
inline int64_t heapGrowth(JNIEnv* env) {
	jclass cls = env->FindClass("java/lang/Runtime");
	jmethodID get = cls == nullptr ? nullptr : env->GetStaticMethodID(cls, "getRuntime", "()Ljava/lang/Runtime;");
	jmethodID most = get == nullptr ? nullptr : env->GetMethodID(cls, "maxMemory", "()J");
	jmethodID total = most == nullptr ? nullptr : env->GetMethodID(cls, "totalMemory", "()J");
	jobject runtime = total == nullptr ? nullptr : env->CallStaticObjectMethod(cls, get);
	int64_t left = -1;
	if (runtime != nullptr && !env->ExceptionCheck()) left = env->CallLongMethod(runtime, most) - env->CallLongMethod(runtime, total);
	if (env->ExceptionCheck()) {
		env->ExceptionClear();
		left = -1;
	}
	if (runtime != nullptr) env->DeleteLocalRef(runtime);
	if (cls != nullptr) env->DeleteLocalRef(cls);
	return left;
}

// The thread. It holds the library (see freeAside), so that Java may unload it
// meanwhile, and lets go of it as it ends. If the process ends first, Windows
// ends the thread and takes the memory back itself.
inline DWORD WINAPI freesAside(void* library) {
	FreedAside& a = freedAside();
	if (a.hold > 0) Sleep(a.hold);
	free(a.buf);
	AcquireSRWLockExclusive(&a.lock);
	a.bytes = 0;
	ReleaseSRWLockExclusive(&a.lock);
	WakeAllConditionVariable(&a.done);
	FreeLibraryAndExitThread((HMODULE)library, 0);
	return 0;
}

// Has buf (from malloc) freed by the thread, or returns false: the caller is
// to free it. That is so after a read that failed, too (nothing is shown then,
// and Java can be asked nothing with an exception pending).
//
// In the time it takes, others can fill no more than about as many bytes as
// are given back (both go at about 8 GB/s), but Java may ask for the rest of
// its heap in one go: so there must be room for each.
inline bool freeAside(JNIEnv* env, void* buf) {
	if (buf == nullptr || env->ExceptionCheck()) return false;
	const uint64_t bytes = _msize(buf);
	FreedAside& a = freedAside();
	if (bytes < a.least) return false;
	const int64_t growth = heapGrowth(env);
	if (growth < 0 || !hasFree(a, bytes + FreedAside::reserve, (uint64_t)growth + FreedAside::reserve)) return false;
	bool begun = false;
	AcquireSRWLockExclusive(&a.lock);
	HMODULE library = nullptr;
	if (a.bytes == 0 && GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS, reinterpret_cast<LPCWSTR>(&freesAside), &library)) {
		a.buf = buf;
		a.bytes = bytes;
		// (with the usual stack: what other programs loaded into this one, such as
		// drivers and virus scanners, runs on it too, as every thread starts)
		const HANDLE thread = CreateThread(nullptr, 0, freesAside, library, 0, nullptr);
		begun = thread != nullptr;
		if (begun) {
			CloseHandle(thread);
			a.count++;
		}
		else {
			a.bytes = 0;
			FreeLibrary(library);
		}
	}
	ReleaseSRWLockExclusive(&a.lock);
	return begun;
}

// Before a read takes a buffer of so many bytes: if they do not fit beside
// the one being freed, waits until that is gone.
inline void roomForBuffer(uint64_t bytes) {
	FreedAside& a = freedAside();
	AcquireSRWLockExclusive(&a.lock);
	if (a.bytes > 0 && !hasFree(a, bytes + FreedAside::reserve, bytes + FreedAside::reserve)) {
		a.waits++;
		while (a.bytes > 0) SleepConditionVariableSRW(&a.done, &a.lock, INFINITE, 0);
	}
	ReleaseSRWLockExclusive(&a.lock);
}

} // namespace pfv

#endif

#endif
