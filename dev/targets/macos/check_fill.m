#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include <stdio.h>
#include <string.h>

static int checkFill(NSURL *url) {
    id<MTLDevice> device = MTLCreateSystemDefaultDevice();
    if (!device) return 77;
    printf("Device: %s\n", device.name.UTF8String);

    NSError *error = nil;
    id<MTLLibrary> library = [device newLibraryWithURL:url error:&error];
    if (library.functionNames.count != 1) {
        NSLog(@"Expected one kernel: %@ %@", library.functionNames, error);
        return 1;
    }
    id<MTLFunction> kernel = [library newFunctionWithName:library.functionNames.firstObject];
    if (!kernel || kernel.functionType != MTLFunctionTypeKernel) return 1;
    printf("Kernel: %s\n", kernel.name.UTF8String);
    MTLComputePipelineReflection *reflection = nil;
    id<MTLComputePipelineState> pipeline =
        [device newComputePipelineStateWithFunction:kernel options:MTLPipelineOptionArgumentInfo
                                         reflection:&reflection error:&error];
    if (!pipeline || reflection.arguments.count != 3) {
        NSLog(@"Expected a compute pipeline with three bindings: %@ %@", reflection, error);
        return 1;
    }
    unsigned slots = 0;
    for (MTLArgument *arg in reflection.arguments) {
        NSLog(@"%@", arg);
        if (arg.type != MTLArgumentTypeBuffer || arg.index > 2 ||
            (arg.access == MTLArgumentAccessReadOnly) != (arg.index != 0)) return 1;
        slots |= 1u << arg.index;
    }
    if (slots != 7) return 1;

    // Slang's natural Metal layout: float, packed_float4, float.
    const float settings[] = {2, -3};
    const float color[] = {4, 5, 6, 7};
    const float expected[] = {2, 4, 5, 6, 7, -3};
    id<MTLBuffer> output = [device newBufferWithLength:256 options:MTLResourceStorageModeShared];
    id<MTLCommandQueue> queue = [device newCommandQueue];
    id<MTLCommandBuffer> command = [queue commandBuffer];
    id<MTLComputeCommandEncoder> encoder = [command computeCommandEncoder];
    if (!output.contents || !encoder) return 1;
    memset(output.contents, 0xa5, output.length);
    [encoder setComputePipelineState:pipeline];
    [encoder setBuffer:output offset:0 atIndex:0];
    [encoder setBytes:settings length:sizeof(settings) atIndex:1];
    [encoder setBytes:color length:sizeof(color) atIndex:2];
    [encoder dispatchThreadgroups:MTLSizeMake(1, 1, 1) threadsPerThreadgroup:MTLSizeMake(1, 1, 1)];
    [encoder endEncoding];
    [command commit];
    [command waitUntilCompleted];
    if (command.status != MTLCommandBufferStatusCompleted) {
        NSLog(@"Dispatch failed: %@", command.error);
        return 1;
    }
    const float *actual = output.contents;
    printf("Tile: %g %g %g %g %g %g\n", actual[0], actual[1], actual[2], actual[3], actual[4], actual[5]);
    if (memcmp(actual, expected, sizeof(expected))) return 1;
    const unsigned char *bytes = output.contents;
    for (NSUInteger i = sizeof(expected); i < output.length; ++i) {
        if (bytes[i] != 0xa5) {
            NSLog(@"Unexpected write after Tile at byte %lu", (unsigned long)i);
            return 1;
        }
    }
    puts("Readback matched");
    return 0;
}

int main(int argc, const char *argv[]) {
    @autoreleasepool {
        if (argc != 2) return 1;
        return checkFill([NSURL fileURLWithPath:[NSString stringWithUTF8String:argv[1]]]);
    }
}
